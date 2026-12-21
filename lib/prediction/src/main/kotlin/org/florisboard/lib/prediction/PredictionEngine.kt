/*
 * Copyright (C) 2026 The FlorisBoard Contributors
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

package org.florisboard.lib.prediction

import org.florisboard.lib.prediction.neural.NeuralReranker
import java.util.Collections
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * The words before the input, used as language-model context.
 *
 * @property words Previous words of the current sentence, most recent last, normalised lower case
 *  ([TextFolding.normalizeWord]).
 * @property startsSentence True when [words] begins at a sentence or field start, so the sentence-start token
 *  precedes `words[0]` (or the input itself when [words] is empty). When false, the context before `words[0]` is
 *  unknown.
 * @property languageHintWords Earlier words (previous sentences) used only as evidence for the language mix, never
 *  as n-gram context.
 */
data class PredictionContext(
    val words: List<String> = emptyList(),
    val startsSentence: Boolean = true,
    val languageHintWords: List<String> = emptyList(),
) {
    companion object {
        /** The start of an empty field. */
        val FieldStart = PredictionContext()
    }
}

enum class CandidateKind {
    /** A lexicon word whose key form equals the input. */
    EXACT,
    /** A longer word that starts with the input, or with a corrected form of it. */
    COMPLETION,
    /** A different full word within the edit budget. */
    CORRECTION,
    /** A prediction for empty input. */
    NEXT_WORD,
    /** The typed input itself when it is not a lexicon word. */
    LITERAL,
}

/**
 * One suggestion.
 *
 * @property word Surface form to commit (lower case; see [isCapitalized]).
 * @property keyForm [TextFolding.keyForm] of [word].
 * @property language Language whose model gives the word the highest weighted probability.
 * @property logPosterior Natural log of [prob].
 * @property prob Posterior over all candidates of this call (including the unknown literal, if any).
 * @property editCost Channel cost `-ln P(input | word)` in nats (0 for next-word predictions).
 * @property edits Number of edit operations on the cheapest alignment.
 * @property isCapitalized The language model writes this word with capitals (an initial capital, all capitals or
 *  mixed case). Sentence-start capitalisation is left to the caller.
 * @property isPersonal The word comes from the [PersonalOverlay] or is a protected literal.
 * @property displayForm The written form to show and commit: [word] with the model's letter case when
 *  [isCapitalized] ("I'm", "Amsterdam", "iPhone"), otherwise [word] itself. Input case is left to the caller.
 */
data class Candidate(
    val word: String,
    val keyForm: String,
    val language: String,
    val kind: CandidateKind,
    val logPosterior: Double,
    val prob: Double,
    val editCost: Double,
    val edits: Int,
    val isCapitalized: Boolean,
    val isPersonal: Boolean = false,
    val displayForm: String = word,
)

/**
 * The best alternative to a committed word given the next word ([PredictionEngine.proposeRevision]), before the
 * thresholds of [PredictionEngine.revise] are applied.
 *
 * @property candidate The replacement (best surface of the best key form other than the committed word's).
 * @property margin Joint log-odds of [candidate]'s key form against the committed word's key form.
 * @property rightGain `ln P(next | candidate) - ln P(next | committed word)` in the language mixture.
 * @property extraCost Channel cost of the typed letters under [candidate] minus under the committed word (nats).
 * @property isShort The typed word has at most [EngineConfig.shortInputLength] letters.
 * @property committedClass How the committed word relates to the vocabularies.
 * @property passes Every condition of [PredictionEngine.revise] holds (margin, right gain, extra cost, taps, committed
 *  class); [PredictionEngine.revise] returns [candidate] exactly then.
 */
data class RevisionProposal(
    val candidate: Candidate,
    val margin: Double,
    val rightGain: Double,
    val extraCost: Double,
    val isShort: Boolean,
    val committedClass: CommittedClass,
    val passes: Boolean,
) {
    enum class CommittedClass {
        /** A dictionary word ([WordLanguageModel.isListedWord]) of some language. */
        LISTED,
        /** A valid word that no language lists: a name, a brand, chat slang. */
        VALID,
        /** In a vocabulary, but not a valid word. */
        NOT_VALID,
        /** The typed letters, in no vocabulary. */
        UNKNOWN,
    }
}

/**
 * Result of [PredictionEngine.suggest].
 *
 * @property input The normalised input.
 * @property candidates Candidates by descending posterior, deduplicated by surface form.
 * @property autocorrect The word to commit instead of the input when the user ends the word (space), or null.
 * @property literal The typed input as a candidate (a known [CandidateKind.EXACT] word or a
 *  [CandidateKind.LITERAL]); null for empty input.
 * @property isLiteralKnown The input's key form is a word in at least one language or the personal overlay, or the
 *  input is protected.
 * @property languageWeights Mixture weight per language used for this call.
 */
class SuggestResult internal constructor(
    val input: String,
    val keyForm: String,
    val candidates: List<Candidate>,
    val autocorrect: Candidate?,
    val literal: Candidate?,
    val isLiteralKnown: Boolean,
    val languageWeights: Map<String, Double>,
    private val config: EngineConfig,
) {
    /**
     * Ordered entries for the suggestion strip, at most [limit].
     *
     * Slot 0 is the [autocorrect] target if there is one (with [EngineConfig.autocorrectRankedSlot] it is ranked
     * by posterior instead, but never placed after index 2). The rest follow by posterior, one per key form,
     * optionally favouring longer words ([EngineConfig.displaySavingsWeight]). While an autocorrect is pending, the
     * literal input goes to [EngineConfig.pendingLiteralSlot] (inside the first three slots) so the user can keep
     * it. Without one, a known literal goes to index 3 when at least three other candidates have non-negligible
     * probability (tapping it would save no keystroke; space commits it) and keeps its rank otherwise, and an
     * unknown literal is not shown. Remaining room is filled with other surface forms of already shown key forms
     * ("één" after "een").
     */
    fun displaySlots(limit: Int = 8): List<Candidate> {
        if (limit <= 0) return emptyList()
        val ac = autocorrect
        val savingsWeight = if (keyForm.isNotEmpty()) {
            if (config.completionDisplaySavingsWeight != 0.0) config.completionDisplaySavingsWeight else config.displaySavingsWeight
        } else {
            config.displaySavingsWeight
        }
        val editPen = if (keyForm.isNotEmpty() && ac == null) config.editDisplayPenalty else 0.0
        fun order(c: Candidate): Double {
            var s = c.logPosterior
            if (savingsWeight != 0.0) s += savingsWeight * ln(1.0 + maxOf(0, c.keyForm.length - keyForm.length))
            if (editPen != 0.0 && c.edits > 0) s -= editPen * c.edits
            return s
        }

        val rest = ArrayList<Candidate>()
        val restKeyForms = HashSet<String>()
        ac?.let { restKeyForms.add(it.keyForm) }
        for (c in candidates) {
            if (c.keyForm == keyForm && keyForm.isNotEmpty()) continue
            if (restKeyForms.add(c.keyForm)) rest.add(c)
        }
        if (savingsWeight != 0.0 || editPen != 0.0) rest.sortByDescending { order(it) }
        val main = ArrayList<Candidate>(rest.size + 1)
        main.addAll(rest)
        if (ac != null) {
            val at = if (config.autocorrectRankedSlot) minOf(2, rest.count { order(it) > order(ac) }) else 0
            main.add(at, ac)
        }

        val lit = literal?.takeIf { l -> ac == null || l.word != ac.word }
        val literalIndex = when {
            lit == null -> -1
            ac != null -> config.pendingLiteralSlot.coerceAtLeast(0)
            !isLiteralKnown -> -1
            rest.count { it.prob >= config.negligibleProb } >= 3 -> 3
            else -> -2 // natural rank
        }
        val out = ArrayList<Candidate>(limit)
        val seenKeyForms = HashSet<String>()
        val seenWords = HashSet<String>()
        var literalPlaced = lit == null || literalIndex == -1
        for (c in main) {
            if (out.size >= limit) break
            if (!literalPlaced && (out.size == literalIndex || (literalIndex == -2 && lit!!.prob >= c.prob))) {
                out.add(lit!!)
                literalPlaced = true
                if (out.size >= limit) break
            }
            out.add(c)
            seenKeyForms.add(c.keyForm)
            seenWords.add(c.word)
        }
        if (!literalPlaced && out.size < limit) out.add(lit!!)
        lit?.let { seenWords.add(it.word); seenKeyForms.add(it.keyForm) }
        if (out.size < limit) {
            for (c in candidates) {
                if (out.size >= limit) break
                if (c.word !in seenWords && c.keyForm in seenKeyForms && c.prob >= config.negligibleProb) {
                    out.add(c)
                    seenWords.add(c.word)
                }
            }
        }
        return out
    }

    override fun toString(): String = "SuggestResult(input=$input, autocorrect=${autocorrect?.word}, " +
        "slots=${displaySlots().map { it.word }})"
}

/**
 * Word prediction, completion and autocorrect over one or more languages.
 *
 * Every candidate `w` gets the score `ln P_mix(w | context) + alpha * ln P(input | w)`, where
 * `P_mix(w | ctx) = sum_l pi_l * P_l(w | ctx)` mixes the language models with per-call weights `pi` (a prior
 * favouring the primary language, updated by how well each model explains the context words), and the channel
 * term comes from the [Decoder] (key-code or touch-point spatial model plus edit costs). Scores are normalised
 * into a posterior with log-sum-exp. See [EngineConfig] for the tunables and [suggest] for the decision rules.
 * [revise] re-decides the previous word once the next one is committed (right-context revision).
 *
 * Models are indexed by position: index 0 is the primary language. User words come in through an optional
 * [PersonalOverlay] ([withPersonalOverlay]), never-correct words through the `isProtected` predicate of [suggest]
 * and words that must not be offered (possibly offensive words, see [WordBlocklist]) through its `isBlocked`
 * predicate.
 *
 * Scope: the channel models the 26 letter keys `a`-`z` on the given geometry (QWERTY by default). Input with other
 * letters (`ä`, `ö`, `ß`, `é`, ...) is matched and completed on its key form, but without touch points and never
 * autocorrected, so enable the engine only for languages typed on such a layout (nl, en) or pass real key centres.
 *
 * The public constructor builds a [Lexicon] per model, which sorts the whole vocabulary (tens of milliseconds per
 * 150k words on a desktop JVM, more on a phone): construct engines off the main thread. [fromLexicons] reuses
 * lexicons that were built before, so engines for several language orders (`nl, en` and `en, nl`) share them.
 * Instances are immutable and thread-safe; [withConfig], [withGeometry] and [withPersonalOverlay] reuse the
 * lexicons.
 */
class PredictionEngine private constructor(
    private val shared: Languages,
    private val geometry: SpatialModel,
    val config: EngineConfig,
    /** The user's words, or null. */
    val personalOverlay: PersonalOverlay?,
) {
    private class Lang(val model: WordLanguageModel, val lexicon: Lexicon)

    /** Models, lexicons, and optional neural reranker shared between engines that differ only in configuration. */
    private class Languages(
        val list: List<Lang>,
        val reranker: NeuralReranker? = null,
    ) {
        /**
         * Lazy cross-language id lookup cache for 2-language engines (`crossIds[from][id]` -> id in `1 - from`,
         * `-2` = uncached, `-1` = absent). Shared across `withConfig`/`withGeometry`/`withPersonalOverlay` copies.
         */
        val crossIds: Array<IntArray>? = if (list.size == 2) {
            arrayOf(
                IntArray(list[0].model.vocabularySize) { UNCOMPUTED_ID },
                IntArray(list[1].model.vocabularySize) { UNCOMPUTED_ID },
            )
        } else {
            null
        }

        /** Pre-bound O(1) mapping `modelWordId -> neuralTokenId` (`ShortArray`, unsigned 16-bit, 0 = `<unk>`). */
        val neuralMaps: Array<ShortArray>? = reranker?.let { r ->
            Array(list.size) { r.bindVocabulary(list[it].model) }
        }

        /** Shared 4-slot LRU cache of resolved context snapshots (language weights + cached neural context vector). */
        val contextCacheLock = Any()
        val contextCache = arrayOfNulls<ContextSnapshot>(CONTEXT_CACHE_SLOTS)
        var contextCacheClock = 0L
    }

    private data class ContextWeightKey(
        val secondaryLanguageLogPrior: Double,
        val languageEvidenceWords: Int,
        val languageEvidenceWeight: Double,
        val languageEvidenceDecay: Double,
        val languageEvidenceUnigramMix: Double,
        val oovLogProb: Double,
        val minLanguageWeight: Double,
        val nextWordMinLanguageWeight: Double,
    )

    private val contextWeightKey = ContextWeightKey(
        secondaryLanguageLogPrior = config.secondaryLanguageLogPrior,
        languageEvidenceWords = config.languageEvidenceWords,
        languageEvidenceWeight = config.languageEvidenceWeight,
        languageEvidenceDecay = config.languageEvidenceDecay,
        languageEvidenceUnigramMix = config.languageEvidenceUnigramMix,
        oovLogProb = config.oovLogProb,
        minLanguageWeight = config.minLanguageWeight,
        nextWordMinLanguageWeight = config.nextWordMinLanguageWeight,
    )

    private val langs: List<Lang> get() = shared.list

    /** Decoding sources: the languages, then the personal overlay (if it has words) at [overlayIndex]. */
    private val sources: List<Lang> = personalOverlay?.takeIf { it.size > 0 }
        ?.let { langs + Lang(it.model, it.lexicon) } ?: langs
    private val overlayIndex = if (sources.size > langs.size) langs.size else -1

    private val spatial = geometry.withParameters(config.keySigma, config.touchSigma, config.spatialFloor)
    private val decoder = Decoder(config)
    private val logPriors = DoubleArray(langs.size) { if (it == 0) 0.0 else config.secondaryLanguageLogPrior }

    private class ContextSnapshot(
        val weightKey: ContextWeightKey,
        val context: PredictionContext,
        val ctx: List<LangContext>,
        val rawWeights: DoubleArray,
        val logWeights: DoubleArray,
        val nextWordLogWeights: DoubleArray,
        val weightMap: Map<String, Double>,
    ) {
        @Volatile
        var neuralH: FloatArray? = null
        val neuralComputed: Boolean get() = neuralH != null
        var stamp: Long = 0L
    }

    private class EngineScratch(langCount: Int) {
        val hits = DecodeResult()
        val terms = DoubleArray(langCount)
        var topBuf = IntArray(16)
        var subOrder = IntArray(64)
        var nextIds = IntArray(256)
        var nextScores = DoubleArray(256)
        var neuralTokens = IntArray(32)
        var rerankIdx = IntArray(64)
        var rerankG = DoubleArray(64)
        var rerankZ = DoubleArray(64)

        fun ensureRerank(size: Int) {
            if (rerankIdx.size < size) {
                rerankIdx = IntArray(size)
                rerankG = DoubleArray(size)
                rerankZ = DoubleArray(size)
            }
        }

        fun ensureTopBuf(size: Int): IntArray {
            if (topBuf.size < size) topBuf = IntArray(size)
            return topBuf
        }

        fun ensureSubOrder(size: Int): IntArray {
            if (subOrder.size < size) subOrder = IntArray(maxOf(size, subOrder.size * 2))
            return subOrder
        }

        fun ensureNext(size: Int) {
            if (nextIds.size < size) {
                nextIds = IntArray(size)
                nextScores = DoubleArray(size)
            }
        }
    }

    private val scratches = ThreadLocal.withInitial { EngineScratch(langs.size) }

    private fun resolveContext(context: PredictionContext): ContextSnapshot {
        val key = contextWeightKey
        synchronized(shared.contextCacheLock) {
            val cache = shared.contextCache
            for (i in cache.indices) {
                val snap = cache[i]
                if (snap != null && snap.weightKey == key && snap.context == context) {
                    snap.stamp = ++shared.contextCacheClock
                    return snap
                }
            }
        }
        val ctx = contextIds(context)
        val rawWeights = rawLanguageWeights(ctx)
        val weights = clampWeights(rawWeights, config.minLanguageWeight)
        val logWeights = DoubleArray(weights.size) { ln(weights[it]) }
        val rawMax = rawWeights.max()
        val nwLogWeights = if (langs.size > 1 && rawMax >= 0.90 && config.nextWordMinLanguageWeight < config.minLanguageWeight) {
            val nw = clampWeights(rawWeights, config.nextWordMinLanguageWeight)
            DoubleArray(nw.size) { ln(nw[it]) }
        } else {
            logWeights
        }
        val weightMap = Collections.unmodifiableMap(
            LinkedHashMap<String, Double>(languages.size * 2).apply {
                for (i in languages.indices) put(languages[i], weights[i])
            },
        )
        val snap = ContextSnapshot(key, context, ctx, rawWeights, logWeights, nwLogWeights, weightMap)
        synchronized(shared.contextCacheLock) {
            val cache = shared.contextCache
            var dstIdx = 0
            var dstStamp = Long.MAX_VALUE
            for (i in cache.indices) {
                val existing = cache[i]
                if (existing != null && existing.weightKey == key && existing.context == context) {
                    existing.stamp = ++shared.contextCacheClock
                    return existing
                }
                if (existing == null) {
                    dstIdx = i
                    dstStamp = Long.MIN_VALUE
                } else if (existing.stamp < dstStamp) {
                    dstIdx = i
                    dstStamp = existing.stamp
                }
            }
            snap.stamp = ++shared.contextCacheClock
            cache[dstIdx] = snap
        }
        return snap
    }

    /** Language tags in model order (index 0 = primary). */
    val languages: List<String> = langs.map { it.model.language }

    /** Lexicons in model order. */
    val lexicons: List<Lexicon> get() = langs.map { it.lexicon }

    /** The spatial model with this configuration's channel parameters. */
    val spatialModel: SpatialModel get() = spatial

    /** Optional neural reranker attached to this engine, or null. */
    val reranker: NeuralReranker? get() = shared.reranker

    /**
     * Builds lexicons for [models] (index 0 = primary language, at least one model) and the engine around them.
     * This sorts every vocabulary; call it off the main thread.
     */
    constructor(
        models: List<WordLanguageModel>,
        spatial: SpatialModel = SpatialModel.qwerty(),
        config: EngineConfig = EngineConfig(),
        personalOverlay: PersonalOverlay? = null,
        reranker: NeuralReranker? = null,
    ) : this(Languages(buildLanguages(models), reranker), spatial, config, personalOverlay)

    /** Same models and lexicons with another configuration. */
    fun withConfig(config: EngineConfig): PredictionEngine = PredictionEngine(shared, geometry, config, personalOverlay)

    /** Same models and lexicons with another keyboard geometry. */
    fun withGeometry(spatial: SpatialModel): PredictionEngine = PredictionEngine(shared, spatial, config, personalOverlay)

    /** Same models and lexicons with another personal overlay (null = none). Cheap; does not rebuild lexicons. */
    fun withPersonalOverlay(overlay: PersonalOverlay?): PredictionEngine = PredictionEngine(shared, geometry, config, overlay)

    /** Same models and lexicons with a neural reranker attached (null = none). */
    fun withReranker(reranker: NeuralReranker?): PredictionEngine =
        PredictionEngine(Languages(langs, reranker), geometry, config, personalOverlay)

    /**
     * Suggestions for [input] (the letters typed so far for the current word) after [context].
     *
     * [input] is normalised with [TextFolding.normalizeWord]; empty input yields next-word predictions. [touches],
     * when given with one point per input character in key-pitch units, switch the channel to touch likelihoods.
     *
     * Autocorrect (applied by the caller when the word ends) considers full words only, with their posterior
     * among full words plus, for an unknown literal, the hypothesis that the user meant exactly what was typed:
     * - unknown literal: correct to the best key form `W` when `P(W) >= tauUnknown` (`tauUnknownShort` for short
     *   input), but never when it is shorter than `minUnknownAutocorrectLength`; words that start with exactly the
     *   typed letters count as competing explanations;
     * - known (valid) literal: correct when `ln P(W) - ln P(literal) >= deltaKnown` (`deltaKnownShort`), otherwise
     *   switch to another surface of the same key form ("dont" -> "don't") when the other surfaces beat the typed
     *   spelling by `surfaceSwitchMargin`; between dictionary words ([WordLanguageModel.isListedWord]) the margin
     *   shrinks by `deltaKnownLmSlope` per nat by which the language model prefers `W` beyond `deltaKnownLmOffset`,
     *   in context and without it, for cheap edits only (`deltaKnownLmMaxEditCost`, not below `deltaKnownFloor`);
     * - literal in a vocabulary but not a valid word ([WordLanguageModel.isValidWord] false for every surface of its
     *   key form, with [EngineConfig.validityAware]): like a known literal with the margin `deltaInvalid`
     *   (`deltaInvalidShort`), or like an unknown one with `invalidAsUnknown`, where its own probability still
     *   competes as the hypothesis "keep it";
     * - targets are valid words only ([EngineConfig.validTargetsOnly]); other words keep their probability mass;
     * - protected literal ([isProtected] returns true for the normalised input): counts as a known word and is never
     *   replaced, not even by another surface;
     * - never for input with characters outside `a`-`z` or shorter than `minAutocorrectLength`.
     * The surface of the chosen key form is its most probable one in context. Input longer than
     * `maxDecodeLength` is only looked up exactly.
     *
     * Blocked words ([isBlocked] returns true for the normalised word) are left out of [SuggestResult.candidates],
     * next-word predictions and autocorrect targets, unless the user typed exactly that word. They still count as
     * explanations of the input, so a blocked word that explains a typo best leaves the typo as typed instead of
     * correcting it to the next best word.
     *
     * Two optional inputs come from the user's own data and are off (neutral) by default:
     * - [contextBoost] adds a non-negative log bonus to a word's language-model score (for example how often the user
     *   wrote it after the previous word); it applies to corrections, completions and next-word predictions alike.
     * - [literalBonus] (nats, non-negative) makes keeping the typed letters more likely, for example for a word the
     *   user typed and kept several times: it is added to the unknown-word hypothesis and to every margin a known
     *   literal must be beaten by.
     */
    fun suggest(
        context: PredictionContext,
        input: String,
        touches: List<TouchPoint>? = null,
        isProtected: ((String) -> Boolean)? = null,
        isBlocked: ((String) -> Boolean)? = null,
        contextBoost: ((String) -> Double)? = null,
        literalBonus: Double = 0.0,
    ): SuggestResult {
        val trimmed = input.trim()
        val inputHasUpper = trimmed.any { it.isUpperCase() }
        val norm = TextFolding.normalizeWord(trimmed)
        val kf = TextFolding.keyForm(norm)
        val scratch = scratches.get()
        val snap = resolveContext(context)
        val ctx = snap.ctx
        val logWeights = snap.logWeights
        val weightMap = snap.weightMap
        if (kf.isEmpty()) return nextWord(snap, ctx, snap.nextWordLogWeights, weightMap, isBlocked, contextBoost, scratch)
        val offered = offeredPredicate(norm, isBlocked)
        val bonus = literalBonus.coerceAtLeast(0.0)
        var interp = interpret(norm, kf, snap, ctx, logWeights, touches, isProtected, contextBoost, bonus, includeCompletions = true, scratch = scratch)
        var all = interp.all
        val protectedAgg = interp.protectedAgg
        val literalKnown = interp.literalKnown

        val useTouches = touches != null && touches.size == kf.length && norm == kf
        var autocorrectAgg = if (protectedAgg != null) {
            null
        } else {
            val literalClass = when {
                !literalKnown -> LiteralClass.UNKNOWN
                interp.literalValid -> LiteralClass.VALID
                else -> LiteralClass.INVALID
            }
            decideAutocorrect(norm, kf, all, literalClass, interp.rawUnknownScore, offered, logWeights, bonus, inputHasUpper, useTouches)
        }
        // Cost-bounded 3-edit rescue pass for long unknown typos that failed under maxEdits = 2 (<0.3% of calls).
        if (autocorrectAgg == null && protectedAgg == null && !literalKnown &&
            kf.length >= config.longRescueLength && kf.length <= config.maxDecodeLength &&
            config.longRescueMaxEdits > config.maxEdits && TextFolding.isKeyLetters(norm)
        ) {
            val rescue = interpret(
                norm, kf, snap, ctx, logWeights, touches, isProtected, contextBoost, bonus,
                includeCompletions = true, scratch = scratch, maxEditsOverride = config.longRescueMaxEdits,
            )
            val acRescue = decideAutocorrect(
                norm, kf, rescue.all, LiteralClass.UNKNOWN, rescue.rawUnknownScore, offered, logWeights, bonus, inputHasUpper, useTouches,
            )
            if (acRescue != null) {
                interp = rescue
                all = rescue.all
                autocorrectAgg = acRescue
            }
        }

        val candidates = ArrayList<Candidate>(minOf(all.size, config.maxCandidates))
        val dropInvalid = config.dropInvalidSuggestions
        for (a in all) {
            if (candidates.size >= config.maxCandidates) break
            if (!offered(a)) continue
            // Invalid words still explain the input, but are only shown when typed exactly (as the literal).
            if (dropInvalid && !a.isValid && a.keyForm != kf) continue
            candidates.add(interp.toCandidate(a))
        }

        val autocorrect = autocorrectAgg?.let { a ->
            val kind = if (a.keyForm == kf) CandidateKind.EXACT else CandidateKind.CORRECTION
            candidates.firstOrNull { it.word == a.surface && it.kind == kind } ?: interp.toCandidate(a, kind, a.fullScore)
        }

        val literal = if (literalKnown) {
            val own = interp.literalAgg()!!
            candidates.firstOrNull { it.word == own.surface && it.kind == CandidateKind.EXACT }
                ?: interp.toCandidate(own, CandidateKind.EXACT, own.fullScore)
        } else {
            val lp = interp.unknownScore - interp.lse
            Candidate(
                word = norm, keyForm = kf, language = languages.first(), kind = CandidateKind.LITERAL,
                logPosterior = lp, prob = exp(lp), editCost = interp.literalCost.toDouble(), edits = 0,
                isCapitalized = false,
            )
        }
        return SuggestResult(norm, kf, candidates, autocorrect, literal, literalKnown, weightMap, config)
    }

    /**
     * Right-context revision: once the user has committed the next word [next] (with a separator) after the previous
     * word, decides whether the previous word should become a different word. Returns the replacement, or null to
     * leave the text as it is.
     *
     * [context] holds the words before the previous word (as for [suggest] when it was typed), [typed] the letters the
     * user typed for it, [committed] the word now in the text (the typed letters or their autocorrection) and
     * [touches] the touch points of [typed], if any. Every interpretation `w` of [typed] that [suggest] would consider
     * as a full word (the [EngineConfig.reviseCandidates] best by left-context score, plus the committed word, plus
     * the typed letters as an unknown word when no vocabulary has them) gets the joint score
     *
     *     ln P_mix(w | left context) + ln P_mix(next | w, left context) - alpha * channel(typed | w)
     *
     * where the second factor mixes the languages with the weights of the left context. Scores are summed per key
     * form, and the best key form other than the committed one replaces it when
     * - it wins by [EngineConfig.reviseMargin] ([EngineConfig.reviseMarginShort] for short [typed]) in log-odds,
     * - [next] alone prefers it by at least [EngineConfig.reviseMinRightGain] nats,
     * - its channel cost exceeds the committed word's by at most [EngineConfig.reviseMaxExtraCost] (a slip of the hand),
     * - with [touches], when it only substitutes letters of a valid word typed exactly as committed, by at most
     *   [EngineConfig.reviseMaxTouchSubstitutionCost] (the taps lay off-centre towards the replacement letters), and
     * - the committed word is not a short word that is in a vocabulary but not valid, unless
     *   [EngineConfig.reviseInvalidShort] (chat shorthand such as "wss" that autocorrect kept on purpose).
     * [keepBonus] (nats, non-negative) raises the margin, like the `literalBonus` of [suggest] for a word the user
     * tends to keep. The replacement is the key form's best valid surface ([EngineConfig.validTargetsOnly]; the typed letters
     * themselves are always allowed when a vocabulary has them), never a blocked word other than the typed letters,
     * never another surface of the committed word's key form, and never the typed letters as an unknown word. Nothing
     * is revised when autocorrect or revision is off, when [typed] (with its letter case) has a capital that a
     * sentence start does not explain (a name or acronym the user wrote that way), when [typed] or
     * [committed] is protected ([isProtected], for example never-correct and user dictionary words), when [typed] has
     * characters outside `a`-`z`, is shorter than [EngineConfig.minAutocorrectLength] or longer than
     * [EngineConfig.maxDecodeLength], or when [committed] is not an interpretation of [typed].
     *
     * The caller decides where a revision may apply (the same sentence, words typed letter by letter, no edits in
     * between); see the app's commit path.
     */
    fun revise(
        context: PredictionContext,
        typed: String,
        committed: String,
        next: String,
        touches: List<TouchPoint>? = null,
        isProtected: ((String) -> Boolean)? = null,
        isBlocked: ((String) -> Boolean)? = null,
        keepBonus: Double = 0.0,
    ): Candidate? = proposeRevision(context, typed, committed, next, touches, isProtected, isBlocked, keepBonus)
        ?.takeIf { it.passes }?.candidate

    /**
     * The best replacement [revise] considered, with its margin and right-context gain, whether or not it meets the
     * thresholds (for tuning and diagnostics); null where [revise] does not consider any.
     */
    fun proposeRevision(
        context: PredictionContext,
        typed: String,
        committed: String,
        next: String,
        touches: List<TouchPoint>? = null,
        isProtected: ((String) -> Boolean)? = null,
        isBlocked: ((String) -> Boolean)? = null,
        keepBonus: Double = 0.0,
    ): RevisionProposal? = reviseInternal(context, typed, committed, next, touches, isProtected, isBlocked, trace = null, keepBonus)

    /**
     * [revise] with a line per scored interpretation (surface, left-context score, right-context log probability,
     * joint score, valid/listed flags) and the decision, for diagnostics such as the simulator's `--explain`.
     */
    fun explainRevision(
        context: PredictionContext,
        typed: String,
        committed: String,
        next: String,
        touches: List<TouchPoint>? = null,
    ): List<String> {
        val lines = ArrayList<String>()
        val p = reviseInternal(context, typed, committed, next, touches, null, null, trace = { lines.add(it) })
        lines.add(
            if (p == null) {
                "revision: none considered"
            } else {
                String.format(
                    java.util.Locale.ROOT, "revision: %s %s (margin %.2f, right gain %.2f, extra cost %.2f, committed %s)",
                    if (p.passes) "->" else "not", p.candidate.word, p.margin, p.rightGain, p.extraCost, p.committedClass,
                )
            },
        )
        return lines
    }

    private fun reviseInternal(
        context: PredictionContext,
        typed: String,
        committed: String,
        next: String,
        touches: List<TouchPoint>?,
        isProtected: ((String) -> Boolean)?,
        isBlocked: ((String) -> Boolean)?,
        trace: ((String) -> Unit)?,
        keepBonus: Double = 0.0,
    ): RevisionProposal? {
        if (!config.autocorrectEnabled || !config.reviseEnabled) return null
        if (hasExplicitCapitals(typed.trim(), context)) return null
        val norm = TextFolding.normalizeWord(typed.trim())
        val kf = TextFolding.keyForm(norm)
        val committedNorm = TextFolding.normalizeWord(committed.trim())
        val nextNorm = TextFolding.normalizeWord(next.trim())
        val singleLetterI = config.reviseSingleLetterI && kf.length == 1 && committedNorm == norm &&
            kf[0] in charArrayOf('o', 'k', 'u', 'j')
        if (!TextFolding.isKeyLetters(norm) || kf.length > config.maxDecodeLength) return null
        if (!singleLetterI && kf.length < config.minAutocorrectLength) return null
        if (committedNorm.isEmpty() || TextFolding.keyForm(nextNorm).isEmpty()) return null
        if (isProtected != null && (isProtected(norm) || isProtected(committedNorm))) return null
        val scratch = scratches.get()
        val snap = resolveContext(context)
        val ctx = snap.ctx
        val nextIds = IntArray(langs.size) { l -> idOf(langs[l], nextNorm) }
        val logWeights = if (config.reviseUseNextForLanguage && langs.size > 1) {
            languageWeightsWithNext(ctx, nextIds)
        } else {
            snap.logWeights
        }
        if (singleLetterI) {
            // Only revise single-letter adjacent-key slips ('o', 'k', 'u', 'j') to English "i" when English dominates.
            val enIdx = langs.indexOfFirst { it.model.language == "en" }
            if (enIdx < 0 || exp(logWeights[enIdx]) < 0.70) return null
        }
        val reviseMaxCost = if (committedNorm == norm) {
            val useTouchesRev = touches != null && touches.size == kf.length && norm == kf
            val litCh = Channel.build(kf, spatial, if (useTouchesRev) touches else null)
            val maxExtra = maxOf(config.reviseMaxExtraCost, config.reviseMaxExtraCostUnknown)
            minOf(config.maxChannelCost, litCh.literalCost + maxExtra + 0.05).toFloat()
        } else {
            config.maxChannelCost.toFloat()
        }
        val interp = interpret(
            norm, kf, snap, ctx, logWeights, touches, isProtected = null, includeCompletions = false,
            scratch = scratch, maxCostOverride = reviseMaxCost,
        )
        val offered = offeredPredicate(norm, isBlocked)

        // Interpretations: the best full words by left-context score, the committed word and the typed word.
        val full = interp.all.filter { a -> a.fullScore > Double.NEGATIVE_INFINITY }.sortedByDescending { a -> a.fullScore }
        val hyps = LinkedHashSet<Agg>(full.take(config.reviseCandidates.coerceAtLeast(1)))
        val committedAgg = interp.aggs[committedNorm]?.takeIf { a -> a.fullScore > Double.NEGATIVE_INFINITY }
        committedAgg?.let { a -> hyps.add(a) }
        interp.literalAgg()?.let { a -> hyps.add(a) }
        val committedIsUnknownLiteral = committedAgg == null && !interp.literalKnown && committedNorm == norm
        if (committedAgg == null && !committedIsUnknownLiteral) return null
        val committedKf = committedAgg?.keyForm ?: kf

        val nextUnigrams = DoubleArray(langs.size) { l ->
            val nid = nextIds[l]
            if (nid >= 0) langs[l].model.unigramLogProb(nid) else config.oovLogProb
        }
        val terms = scratch.terms
        fun right(prevIds: IntArray?): Double {
            var best = Double.NEGATIVE_INFINITY
            for (l in langs.indices) {
                val nid = nextIds[l]
                val prev1 = prevIds?.get(l) ?: -1
                val lp = when {
                    nid < 0 -> config.oovLogProb
                    prev1 < 0 -> nextUnigrams[l]
                    else -> langs[l].model.logProb(nid, prev1, ctx[l].prev1)
                }
                val t = logWeights[l] + lp
                terms[l] = t
                if (t > best) best = t
            }
            var sum = 0.0
            for (l in langs.indices) sum += exp(terms[l] - best)
            return best + ln(sum)
        }

        // Joint score per interpretation and per key form.
        val joint = HashMap<Agg, Double>(hyps.size * 2)
        val rightOf = HashMap<Agg, Double>(hyps.size * 2)
        val keyFormMass = HashMap<String, Double>()
        fun addMass(keyForm: String, score: Double) {
            keyFormMass[keyForm] = keyFormMass[keyForm]?.let { m -> logAdd(m, score) } ?: score
        }
        for (a in hyps) {
            val r = right(a.ids)
            rightOf[a] = r
            joint[a] = a.fullScore + r
            addMass(a.keyForm, a.fullScore + r)
        }
        val unknownRight = if (!interp.literalKnown) right(null) else Double.NEGATIVE_INFINITY
        if (!interp.literalKnown) addMass(kf, interp.rawUnknownScore + unknownRight)
        val committedMass = keyFormMass[committedKf] ?: return null
        val committedRight = committedAgg?.let { a -> rightOf.getValue(a) } ?: unknownRight
        if (trace != null) {
            for (a in hyps.sortedByDescending { a -> joint.getValue(a) }) {
                trace(String.format(
                    java.util.Locale.ROOT, "  %-14s left %7.2f  right %7.2f  joint %7.2f  cost %5.2f  %s%s%s",
                    a.surface, a.fullScore, rightOf.getValue(a), joint.getValue(a), a.fullCost,
                    if (a.isValid) "valid" else "not-valid", if (a.isListed) " listed" else "", if (a === committedAgg) "  (committed)" else "",
                ))
            }
            if (!interp.literalKnown) {
                trace(String.format(java.util.Locale.ROOT, "  %-14s left %7.2f  right %7.2f  joint %7.2f  (unknown literal)",
                    norm, interp.rawUnknownScore, unknownRight, interp.rawUnknownScore + unknownRight))
            }
        }

        // The best replacement key form and its best allowed surface. The typed letters as an unknown word are never
        // a replacement: their right-context factor has no n-gram context to compare.
        var target: Agg? = null
        var targetMass = Double.NEGATIVE_INFINITY
        for ((keyForm, mass) in keyFormMass) {
            if (keyForm == committedKf || mass <= targetMass) continue
            if (singleLetterI && keyForm != "i") continue
            val surface = hyps.filter { a ->
                a.keyForm == keyForm && offered(a) && (a.surface == norm || !config.validTargetsOnly || a.isValid)
            }.maxByOrNull { a -> joint.getValue(a) } ?: continue
            target = surface
            targetMass = mass
        }
        if (target == null) return null
        val short = kf.length <= config.shortInputLength
        val margin = targetMass - committedMass
        val rightGain = rightOf.getValue(target) - committedRight
        val committedCost = committedAgg?.fullCost ?: interp.literalCost
        val extraCost = (target.fullCost - committedCost).toDouble()
        // Taps show which keys the user aimed at: a valid word typed exactly is only respelled with other keys when the
        // taps lay off-centre towards them (see EngineConfig.reviseMaxTouchSubstitutionCost).
        val usedTouches = touches != null && touches.size == kf.length && norm == kf
        val tapsContradict = usedTouches && committedAgg != null && committedAgg.isValid && committedKf == kf &&
            isSubstitution(kf, target.keyForm) && extraCost > config.reviseMaxTouchSubstitutionCost
        val committedClass = when {
            committedAgg == null -> RevisionProposal.CommittedClass.UNKNOWN
            committedAgg.isListed -> RevisionProposal.CommittedClass.LISTED
            committedAgg.isValid -> RevisionProposal.CommittedClass.VALID
            else -> RevisionProposal.CommittedClass.NOT_VALID
        }
        // A short word that is not valid has almost no n-gram successors, so the right context cannot argue against it
        // (see EngineConfig.reviseInvalidShort). With touch points, a genuine boundary-tap substitution with strong
        // margin ("tbe" -> "the") is still allowed because the tap itself contradicts the literal key.
        val isTouchBoundarySub = usedTouches && committedKf == kf && isSubstitution(kf, target.keyForm) &&
            extraCost <= config.reviseTouchAmbiguityCost
        val keptInvalidShort = short && committedClass == RevisionProposal.CommittedClass.NOT_VALID &&
            !config.reviseInvalidShort && !(isTouchBoundarySub && extraCost <= 1.0 && margin >= 6.0)
        // A valid word the user typed exactly as it stands (no autocorrection changed its letters) is never revised
        // unless reviseTypedValidWords: replacing a correctly spelled word is a real-word correction.
        val keptTypedValid = !config.reviseTypedValidWords && committedNorm == norm &&
            (committedClass == RevisionProposal.CommittedClass.LISTED || committedClass == RevisionProposal.CommittedClass.VALID)
        val wasAutocorrected = committedNorm != norm && committedKf != kf
        var reqMargin = when {
            wasAutocorrected -> config.reviseMarginAutocorrected +
                config.reviseAutocorrectedExtraCostSlope * maxOf(0.0, extraCost)
            singleLetterI -> 4.0
            committedClass == RevisionProposal.CommittedClass.UNKNOWN && target.isListed -> config.reviseMarginUnknown
            committedClass == RevisionProposal.CommittedClass.UNKNOWN && !target.isListed -> maxOf(config.reviseMargin, 6.5)
            short -> config.reviseMarginShort
            else -> config.reviseMargin
        }
        if (!wasAutocorrected && !singleLetterI && config.reviseLmSlope != 0.0 && config.validityAware && target.isListed &&
            committedAgg != null && extraCost <= 3.8 &&
            (committedClass == RevisionProposal.CommittedClass.LISTED ||
                (committedClass == RevisionProposal.CommittedClass.VALID && config.acronymReliefEnabled && isAllCapsOnly(committedAgg)))
        ) {
            val sharedListed = committedClass == RevisionProposal.CommittedClass.LISTED &&
                langs.indices.any { l ->
                    val cid = committedAgg.ids[l]
                    val tid = target.ids[l]
                    cid >= 0 && tid >= 0 && langs[l].model.isListedWord(cid) && langs[l].model.isListedWord(tid)
                }
            if (sharedListed || (committedClass == RevisionProposal.CommittedClass.VALID && config.acronymReliefEnabled && isAllCapsOnly(committedAgg))) {
                var gap = target.logPmix - committedAgg.logPmix
                if (config.deltaKnownUnigramGap) gap = minOf(gap, unigramMix(target, logWeights) - unigramMix(committedAgg, logWeights))
                gap -= config.deltaKnownLmOffset
                if (gap > 0) {
                    reqMargin = maxOf(minOf(reqMargin, config.reviseMarginFloor), reqMargin - config.reviseLmSlope * gap)
                }
            }
        }
        // Strong right-context gain on a 1-edit listed substitution ("geel->heel", "hij->bij", "hour->your", "in->i'm").
        if (!wasAutocorrected && !singleLetterI && config.reviseRightGainSlope > 0.0 &&
            committedClass == RevisionProposal.CommittedClass.LISTED && target.isListed &&
            isSubstitution(kf, target.keyForm) && target.fullEdits == 1 && extraCost <= 4.1 && rightGain > 2.5
        ) {
            reqMargin = maxOf(minOf(reqMargin, 3.8), reqMargin - config.reviseRightGainSlope * (rightGain - 2.5))
        }
        // Genuine touch-boundary tap substitution: tap geometry itself shows ambiguity between adjacent keys.
        if (!wasAutocorrected && !singleLetterI && keepBonus <= 0.0 && isTouchBoundarySub && config.reviseTouchAmbiguityDiscount > 0.0) {
            reqMargin = maxOf(minOf(reqMargin, 3.6), reqMargin - config.reviseTouchAmbiguityDiscount)
        }
        val reqRightGain = when {
            wasAutocorrected -> config.reviseMinRightGainAutocorrected
            singleLetterI -> 1.7
            isTouchBoundarySub -> minOf(config.reviseMinRightGain, config.reviseMinRightGainTouchAmbiguous)
            else -> config.reviseMinRightGain
        }
        val maxExtraCost = when {
            wasAutocorrected -> config.reviseAutocorrectedMaxExtraCost
            committedClass == RevisionProposal.CommittedClass.UNKNOWN -> config.reviseMaxExtraCostUnknown
            else -> config.reviseMaxExtraCost
        }
        val passes = margin >= reqMargin + keepBonus.coerceAtLeast(0.0) &&
            rightGain >= reqRightGain && extraCost <= maxExtraCost && !tapsContradict &&
            !keptInvalidShort && !keptTypedValid

        // Posterior over the interpretations scored here.
        var lse = Double.NEGATIVE_INFINITY
        for (m in keyFormMass.values) lse = logAdd(lse, m)
        val kind = if (target.keyForm == kf) CandidateKind.EXACT else CandidateKind.CORRECTION
        val candidate = interp.toCandidate(target, kind, joint.getValue(target), lse)
        return RevisionProposal(candidate, margin, rightGain, extraCost, short, committedClass, passes)
    }

    /**
     * True when [typed] has a capital that a sentence start does not explain: a capital after the first letter
     * ("NS", "iPhone") or a first capital in the middle of a sentence ("met Mees en"). The user wrote the word that way
     * on purpose (a name, an acronym, a title-case field), so it is never revised.
     */
    private fun hasExplicitCapitals(typed: String, context: PredictionContext): Boolean {
        val letters = typed.filter { it.isLetter() }
        if (letters.isEmpty()) return false
        if (letters.drop(1).any { it.isUpperCase() }) return true
        val atSentenceStart = context.startsSentence && context.words.isEmpty()
        return letters[0].isUpperCase() && !atSentenceStart
    }

    /** [a] and [b] have the same length and differ by other letters, not by one swap of neighbouring letters. */
    private fun isSubstitution(a: String, b: String): Boolean {
        if (a.length != b.length || a == b) return false
        val diff = a.indices.filter { a[it] != b[it] }
        val isSwap = diff.size == 2 && diff[1] == diff[0] + 1 && a[diff[0]] == b[diff[1]] && a[diff[1]] == b[diff[0]]
        return !isSwap
    }

    /** The typed word itself is always offered, blocked or not. */
    private fun offeredPredicate(norm: String, isBlocked: ((String) -> Boolean)?): (Agg) -> Boolean =
        if (isBlocked == null) { _ -> true } else { a -> a.surface == norm || !isBlocked(a.surface) }

    /** Every interpretation of one non-empty input: decoded words with their scores and the literal hypotheses. */
    private inner class Interpretation(
        val norm: String,
        val keyForm: String,
        val aggs: HashMap<String, Agg>,
        /** By descending score, then surface. */
        val all: List<Agg>,
        val lse: Double,
        val literalKnown: Boolean,
        val literalValid: Boolean,
        val rawUnknownScore: Double,
        val unknownScore: Double,
        val protectedAgg: Agg?,
        val literalCost: Float,
        /** See the `literalBonus` parameter of [suggest]. */
        val literalBonus: Double = 0.0,
    ) {
        /** The known literal: the protected word, the typed surface or another surface of its key form; else null. */
        fun literalAgg(): Agg? {
            if (!literalKnown) return null
            return protectedAgg
                ?: aggs[norm]?.takeIf { it.fullCost < INF }
                ?: all.first { it.keyForm == keyForm && it.fullCost < INF }
        }

        fun toCandidate(a: Agg, kind: CandidateKind = a.kind(keyForm), score: Double = a.score, logNorm: Double = lse): Candidate {
            val lp = score - logNorm
            val cost = if (kind == CandidateKind.COMPLETION) a.complCost else a.fullCost
            val edits = if (kind == CandidateKind.COMPLETION) a.complEdits else a.fullEdits
            return Candidate(
                word = a.surface, keyForm = a.keyForm, language = langs[a.bestLang].model.language, kind = kind,
                logPosterior = lp, prob = exp(lp), editCost = cost.toDouble(), edits = edits,
                isCapitalized = isCapitalized(a), isPersonal = a.isPersonal, displayForm = displayForm(a),
            )
        }
    }

    private fun interpret(
        norm: String,
        kf: String,
        snap: ContextSnapshot,
        ctx: List<LangContext>,
        logWeights: DoubleArray,
        touches: List<TouchPoint>?,
        isProtected: ((String) -> Boolean)?,
        contextBoost: ((String) -> Double)? = null,
        literalBonus: Double = 0.0,
        includeCompletions: Boolean = true,
        scratch: EngineScratch = scratches.get(),
        maxEditsOverride: Int = -1,
        maxCostOverride: Float = config.maxChannelCost.toFloat(),
    ): Interpretation {
        val n = kf.length
        val exactOnly = n > config.maxDecodeLength
        val useTouches = touches != null && touches.size == n && norm == kf
        val short2Enabled = maxEditsOverride < 0 && n in 2..config.shortInputLength &&
            config.shortMaxEdits2Cost > 0.0 && config.maxEditsShort < 2 && config.maxEdits >= 2 &&
            (!config.shortMaxEdits2TouchesOnly || useTouches)
        val maxEdits = when {
            maxEditsOverride >= 0 -> maxEditsOverride
            short2Enabled -> 2
            n <= config.shortInputLength -> config.maxEditsShort
            else -> config.maxEdits
        }
        val maxCostAtMaxEdit = if (short2Enabled) config.shortMaxEdits2Cost.toFloat() else config.maxChannelCost.toFloat()
        val maxSubtreeEdits = if (short2Enabled) config.maxEditsShort else maxEdits
        val channel = Channel.build(kf, spatial, if (useTouches) touches else null)
        val aggs = HashMap<String, Agg>(if (includeCompletions) 256 else 64)
        val hits = scratch.hits
        val topBuf = scratch.ensureTopBuf(config.completionsPerSubtree.coerceAtLeast(1))
        for (l in sources.indices) {
            val lang = sources[l]
            val lex = lang.lexicon
            if (exactOnly) {
                // The search would allocate (n + 1)^2 cells for an answer that can only be the exact key form.
                val pos = lex.find(kf)
                if (pos < 0) continue
                for (g in 0 until lex.groupSize(pos)) {
                    val agg = aggFor(aggs, lex, l, lex.groupId(pos, g), pos)
                    if (channel.literalCost < agg.fullCost) {
                        agg.fullCost = channel.literalCost
                        agg.fullEdits = 0
                    }
                }
                continue
            }
            val subCostCap = if (includeCompletions) {
                val range = lex.prefixRange(kf)
                val hasExactCompl = range.first < range.last &&
                    (range.last - range.first > 1 || lex.keyLength(range.first) > kf.length)
                if (hasExactCompl) {
                    minOf(maxCostOverride, channel.literalCost + config.completionBeam.toFloat() + 0.01f)
                } else {
                    maxCostOverride
                }
            } else {
                maxCostOverride
            }
            val callMaxCost = if (n < config.minAutocorrectLength && includeCompletions && subCostCap < maxCostOverride) {
                subCostCap
            } else {
                maxCostOverride
            }
            val sameLenMaxEdit = short2Enabled && config.shortMaxEdits2SameLengthOnly && includeCompletions
            val maxDepthOverride = if (sameLenMaxEdit) n + 1 else -1
            decoder.decode(
                lex, channel, maxEdits, hits, includeSubtrees = includeCompletions,
                maxCostAtMaxEdit = maxCostAtMaxEdit, maxSubtreeEdits = maxSubtreeEdits,
                maxCostOverride = callMaxCost, maxSubtreeCost = subCostCap,
                maxDepthOverride = maxDepthOverride, sameLengthAtMaxEdit = sameLenMaxEdit,
            )
            for (h in 0 until hits.fullCount) {
                val pos = hits.fullPos[h]
                val cost = hits.fullCost[h]
                for (g in 0 until lex.groupSize(pos)) {
                    val agg = aggFor(aggs, lex, l, lex.groupId(pos, g), pos)
                    if (cost < agg.fullCost) {
                        agg.fullCost = cost
                        agg.fullEdits = hits.fullEdits[h]
                    }
                }
            }
            if (includeCompletions && hits.subtreeCount > 0) {
                expandCompletions(l, lang, ctx.getOrNull(l), kf, hits, aggs, topBuf, scratch)
            }
        }

        // A protected literal is a known word with its typed spelling, even if no lexicon has it.
        val protectedAgg = if (isProtected != null && isProtected(norm)) {
            aggs.getOrPut(norm) { Agg(norm, kf, sources.size) }.also {
                if (channel.literalCost < it.fullCost) {
                    it.fullCost = channel.literalCost
                    it.fullEdits = 0
                }
            }
        } else {
            null
        }

        // Language-model scores.
        val alpha = config.alpha
        val all = ArrayList<Agg>(aggs.size)
        val terms = scratch.terms
        for (agg in aggs.values) {
            scoreLm(agg, ctx, logWeights, terms)
            if (contextBoost != null) agg.logPmix += contextBoost(agg.surface).coerceAtLeast(0.0)
            if (agg === protectedAgg && !agg.isPersonal && agg.ids.all { it < 0 }) {
                agg.logPmix = logAdd(agg.logPmix, config.personalWordLogProb)
                agg.isPersonal = true
            }
            if (agg === protectedAgg) {
                agg.isValid = true
                agg.isListed = false
            }
            val fullScore = if (agg.fullCost < INF) agg.logPmix - alpha * agg.fullCost else Double.NEGATIVE_INFINITY
            val complScore = if (agg.complCost < INF) {
                agg.logPmix - alpha * agg.complCost + config.completionLogPenalty - config.completionEditPenalty * agg.complEdits
            } else {
                Double.NEGATIVE_INFINITY
            }
            agg.fullScore = fullScore
            agg.complScore = complScore
            agg.isCompletion = complScore > fullScore
            agg.score = max(fullScore, complScore)
            all.add(agg)
        }
        all.sortWith(compareByDescending<Agg> { it.score }.thenBy { it.surface })
        // Optional neural reranking of top completions and full-word hypotheses using the cached context vector h.
        if (shared.reranker != null && config.neuralEnabled && all.size >= 2) {
            var reranked = false
            if (includeCompletions && config.neuralCompletionWeight > 0.0 && config.neuralCompletionMaxCandidates > 0) {
                // On a live keyboard `snap.neuralComputed` is already true from `nextWord()` at empty input (~5 us).
                // On cold full-word calls, only run a Transformer prefill for single-letter prefixes.
                if (snap.neuralComputed || kf.length == 1) {
                    val h = neuralContextVector(snap, scratch)
                    if (h != null && rerankCompletions(h, all, config.neuralCompletionMaxCandidates, config.neuralCompletionWeight, scratch)) {
                        reranked = true
                    }
                }
            }
            if (config.neuralAutocorrectWeight > 0.0 && config.neuralAutocorrectMaxCandidates > 0) {
                if (shouldRerankFullWords(all, kf, snap.neuralComputed)) {
                    val h = neuralContextVector(snap, scratch)
                    if (h != null && rerankFullWords(h, kf, all, config.neuralAutocorrectMaxCandidates, config.neuralAutocorrectWeight, alpha, scratch)) {
                        reranked = true
                    }
                }
            }
            if (reranked) {
                all.sortWith(compareByDescending<Agg> { it.score }.thenBy { it.surface })
            }
        }
        val literalKnown = protectedAgg != null || aggs.values.any { it.keyForm == kf && it.fullCost < INF }
        // A literal whose key form has no valid surface ("grea", "mischien") is replaced more readily (deltaInvalid).
        val literalValid = protectedAgg != null || !config.validityAware ||
            aggs.values.any { it.keyForm == kf && it.fullCost < INF && it.isValid }
        val rawUnknownScore = config.unknownWordLogProb + config.unknownWordPerLetterLogProb * n - alpha * channel.literalCost +
            literalBonus
        val unknownScore = if (literalKnown) Double.NEGATIVE_INFINITY else rawUnknownScore

        // Posterior over every interpretation.
        var maxScore = unknownScore
        for (a in all) if (a.score > maxScore) maxScore = a.score
        var sum = if (unknownScore > Double.NEGATIVE_INFINITY) exp(unknownScore - maxScore) else 0.0
        for (a in all) sum += exp(a.score - maxScore)
        val lse = maxScore + ln(sum)
        return Interpretation(
            norm, kf, aggs, all, lse, literalKnown, literalValid, rawUnknownScore, unknownScore, protectedAgg,
            channel.literalCost, literalBonus,
        )
    }

    // ------------------------------------------------------------------------------------------------ internals

    private class Agg(val surface: String, val keyForm: String, languages: Int) {
        val ids = IntArray(languages) { -1 }
        var fullCost = INF
        var fullEdits = 0
        var complCost = INF
        var complEdits = 0
        var logPmix = 0.0
        var bestLang = 0
        var score = 0.0
        var fullScore = Double.NEGATIVE_INFINITY
        var complScore = Double.NEGATIVE_INFINITY
        var isCompletion = false
        var isPersonal = false
        /** Optional pre-computed logProb from `topNextInto` for language 0 and 1 (NaN if unset). */
        var preLp0 = Double.NaN
        var preLp1 = Double.NaN
        /** A valid word in at least one language, a personal word or a protected literal. */
        var isValid = true
        /** A dictionary word ([WordLanguageModel.isListedWord]) of at least one language and not a personal word. */
        var isListed = false

        fun kind(inputKeyForm: String): CandidateKind = when {
            isCompletion -> CandidateKind.COMPLETION
            keyForm == inputKeyForm -> CandidateKind.EXACT
            else -> CandidateKind.CORRECTION
        }
    }

    /** Context ids per language: `prev1`, `prev2`, then for every evidence word its id and context. */
    private class LangContext(
        val prev1: Int,
        val prev2: Int,
        val evidenceIds: IntArray,
        val evidencePrev1: IntArray,
        val evidencePrev2: IntArray,
    ) {
        /** Context successors as (lexicon positions ascending, ids), filled lazily once per call. */
        var successors: Pair<IntArray, IntArray>? = null
    }

    private fun aggFor(aggs: HashMap<String, Agg>, lex: Lexicon, l: Int, id: Int, pos: Int): Agg {
        val surface = lex.model.word(id)
        var agg = aggs[surface]
        if (agg == null) {
            val kf = if (TextFolding.isKeyLetters(surface)) surface else lex.keyForm(pos)
            agg = Agg(surface, kf, sources.size)
            aggs[surface] = agg
        }
        agg.ids[l] = id
        return agg
    }

    private fun isCapitalized(a: Agg): Boolean {
        val id = a.ids[a.bestLang]
        if (id >= 0) return langs[a.bestLang].model.isCapitalized(id)
        val oid = if (overlayIndex >= 0) a.ids[overlayIndex] else -1
        return oid >= 0 && sources[overlayIndex].model.isCapitalized(oid)
    }

    /** The written form from the same model that [isCapitalized] asks; the surface itself when it is lower case. */
    private fun displayForm(a: Agg): String {
        val id = a.ids[a.bestLang]
        if (id >= 0) {
            val model = langs[a.bestLang].model
            return if (model.isCapitalized(id)) model.displayForm(id) else a.surface
        }
        val oid = if (overlayIndex >= 0) a.ids[overlayIndex] else -1
        if (oid < 0) return a.surface
        val overlay = sources[overlayIndex].model
        return if (overlay.isCapitalized(oid)) overlay.displayForm(oid) else a.surface
    }

    private fun idOf(lang: Lang, word: String): Int {
        val norm = TextFolding.normalizeWord(word)
        val id = lang.model.wordId(norm)
        if (id >= 0) return id
        val pos = lang.lexicon.find(TextFolding.keyForm(norm))
        return if (pos >= 0) lang.lexicon.groupId(pos, 0) else -1
    }

    private fun contextIds(context: PredictionContext): List<LangContext> {
        val words = context.words
        val hints = context.languageHintWords
        val k = config.languageEvidenceWords.coerceAtLeast(0)
        val evidenceStart = maxOf(0, hints.size + words.size - k)
        return langs.map { lang ->
            val bos = lang.model.bosId
            val all = (hints + words).map { idOf(lang, it) }
            // Context of each position: within hints a plain chain; within words (and for the input) never a hint,
            // but <s> before the first word if the words start a sentence, otherwise unknown.
            fun prevOf(j: Int, back: Int): Int {
                val p = j - back
                val wordStart = hints.size
                if (j >= wordStart && p < wordStart) {
                    return if (context.startsSentence && p == wordStart - 1) bos else -1
                }
                return if (p >= 0) all[p] else -1
            }
            val total = all.size
            val prev1 = prevOf(total, 1)
            val prev2 = prevOf(total, 2)
            val m = total - evidenceStart
            LangContext(
                prev1 = prev1,
                prev2 = prev2,
                evidenceIds = IntArray(m) { all[evidenceStart + it] },
                evidencePrev1 = IntArray(m) { prevOf(evidenceStart + it, 1) },
                evidencePrev2 = IntArray(m) { prevOf(evidenceStart + it, 2) },
            )
        }
    }

    private fun rawLanguageWeights(ctx: List<LangContext>): DoubleArray {
        val l = langs.size
        val s = DoubleArray(l) { logPriors[it] }
        val uMix = config.languageEvidenceUnigramMix.coerceIn(0.0, 1.0)
        val oov = config.oovLogProb
        for (i in 0 until l) {
            val model = langs[i].model
            val c = ctx[i]
            val m = c.evidenceIds.size
            var acc = 0.0
            for (j in 0 until m) {
                val id = c.evidenceIds[j]
                val lp = if (id >= 0) {
                    val clp = max(model.logProb(id, c.evidencePrev1[j], c.evidencePrev2[j]), oov)
                    if (uMix > 0.0 && m >= 2 && model.usesContext) {
                        val ulp = max(model.unigramLogProb(id), oov)
                        (1.0 - uMix) * clp + uMix * ulp
                    } else {
                        clp
                    }
                } else {
                    oov
                }
                acc += config.languageEvidenceDecay.pow(m - 1 - j) * lp
            }
            s[i] += config.languageEvidenceWeight * acc
        }
        val mx = s.max()
        val w = DoubleArray(l) { exp(s[it] - mx) }
        val sum = w.sum()
        for (i in 0 until l) w[i] /= sum
        return w
    }

    private fun clampWeights(raw: DoubleArray, minWeight: Double): DoubleArray {
        val l = raw.size
        val w = DoubleArray(l) { max(raw[it], minWeight) }
        val sum = w.sum()
        for (i in 0 until l) w[i] /= sum
        return w
    }

    private fun languageWeightsWithNext(ctx: List<LangContext>, nextIds: IntArray): DoubleArray {
        val l = langs.size
        val s = DoubleArray(l) { logPriors[it] }
        val uMix = config.languageEvidenceUnigramMix.coerceIn(0.0, 1.0)
        val oov = config.oovLogProb
        val decay = config.languageEvidenceDecay
        for (i in 0 until l) {
            val model = langs[i].model
            val c = ctx[i]
            val m = c.evidenceIds.size
            var acc = 0.0
            for (j in 0 until m) {
                val id = c.evidenceIds[j]
                val lp = if (id >= 0) {
                    val clp = max(model.logProb(id, c.evidencePrev1[j], c.evidencePrev2[j]), oov)
                    if (uMix > 0.0 && m >= 2 && model.usesContext) {
                        val ulp = max(model.unigramLogProb(id), oov)
                        (1.0 - uMix) * clp + uMix * ulp
                    } else {
                        clp
                    }
                } else {
                    oov
                }
                acc += decay.pow(m - j) * lp
            }
            // Add next word's unigram evidence (since the previous word between ctx and next is being revised).
            val nid = nextIds[i]
            val nlp = if (nid >= 0) max(model.unigramLogProb(nid), oov) else oov
            acc += nlp
            s[i] += config.languageEvidenceWeight * acc
        }
        val mx = s.max()
        val w = DoubleArray(l) { exp(s[it] - mx) }
        var sum = w.sum()
        for (i in 0 until l) w[i] = max(w[i] / sum, config.minLanguageWeight)
        sum = w.sum()
        return DoubleArray(l) { ln(w[it] / sum) }
    }

    private fun isAllCapsOnly(a: Agg): Boolean {
        var found = false
        for (l in langs.indices) {
            val id = a.ids[l]
            if (id < 0) continue
            val m = langs[l].model
            if (!m.isValidWord(id)) continue
            found = true
            if (!m.isAllCaps(id)) return false
        }
        return found
    }

    private fun isTitleNameOnly(a: Agg): Boolean {
        var found = false
        for (l in langs.indices) {
            val id = a.ids[l]
            if (id < 0) continue
            val m = langs[l].model
            if (!m.isValidWord(id)) continue
            found = true
            if (!m.isCapitalized(id) || m.isAllCaps(id) || m.isListedWord(id)) return false
        }
        return found
    }

    /** Successor ids of the context sorted by lexicon position, for range queries during completion. */
    private fun successors(lang: Lang, c: LangContext?, scratch: EngineScratch): Pair<IntArray, IntArray> {
        if (c == null) return NO_SUCCESSORS
        c.successors?.let { return it }
        val limit = config.contextSuccessors
        if (limit <= 0) {
            c.successors = NO_SUCCESSORS
            return NO_SUCCESSORS
        }
        scratch.ensureNext(limit)
        val count = lang.model.topNextInto(c.prev1, c.prev2, limit, scratch.nextIds, scratch.nextScores)
        val lex = lang.lexicon
        val posArr = IntArray(count)
        val idArr = IntArray(count)
        var m = 0
        for (i in 0 until count) {
            val id = scratch.nextIds[i]
            val pos = lex.positionOf(id)
            if (pos >= 0) {
                posArr[m] = pos
                idArr[m] = id
                m++
            }
        }
        // Sort parallel arrays (posArr, idArr) ascending by posArr (m <= 256, Shell/insertion sort is fast & alloc-free).
        var gap = m ushr 1
        while (gap > 0) {
            for (i in gap until m) {
                val pv = posArr[i]
                val iv = idArr[i]
                var j = i
                while (j >= gap && posArr[j - gap] > pv) {
                    posArr[j] = posArr[j - gap]
                    idArr[j] = idArr[j - gap]
                    j -= gap
                }
                posArr[j] = pv
                idArr[j] = iv
            }
            gap = gap ushr 1
        }
        val result = if (m == count) posArr to idArr else posArr.copyOf(m) to idArr.copyOf(m)
        c.successors = result
        return result
    }

    /** [c] is the source's context, or null for the personal overlay (no context successors). */
    private fun expandCompletions(
        l: Int,
        lang: Lang,
        c: LangContext?,
        kf: String,
        hits: DecodeResult,
        aggs: HashMap<String, Agg>,
        topBuf: IntArray,
        scratch: EngineScratch,
    ) {
        val lex = lang.lexicon
        val nSub = hits.subtreeCount
        val order = scratch.ensureSubOrder(nSub)
        val subCost = hits.subCost
        for (i in 0 until nSub) order[i] = i
        // Primitive insertion sort by subCost ascending (stable, zero Integer boxing).
        for (i in 1 until nSub) {
            val idx = order[i]
            val cost = subCost[idx]
            var j = i - 1
            while (j >= 0 && subCost[order[j]] > cost) {
                order[j + 1] = order[j]
                j--
            }
            order[j + 1] = idx
        }
        val bestCost = subCost[order[0]]
        var succPair: Pair<IntArray, IntArray>? = null
        var expanded = 0
        val kTop = config.completionsPerSubtree.coerceAtLeast(1)
        val exactLimit = if (shared.reranker != null && config.neuralEnabled && config.neuralCompletionWeight > 0.0) {
            maxOf(config.exactPrefixCompletionsLimit, config.neuralCompletionMaxCandidates).coerceAtLeast(1)
        } else {
            config.exactPrefixCompletionsLimit.coerceAtLeast(1)
        }
        for (o in 0 until nSub) {
            val s = order[o]
            val cost = subCost[s]
            if (expanded >= config.maxCompletionSubtrees || cost > bestCost + config.completionBeam) break
            expanded++
            val from = if (hits.subOwnWord[s]) hits.subLo[s] + 1 else hits.subLo[s]
            val hi = hits.subHi[s]
            val edits = hits.subEdits[s]
            // For the exact-prefix subtree, query native context-conditioned topCompletionsInto when available
            // so strong contextual completions outside top-8 unigrams and top-256 global successors are never missed.
            if (config.useExactPrefixCompletions && c != null && edits == 0 && hits.subDepth[s] == kf.length) {
                scratch.ensureNext(exactLimit)
                val nExact = lang.model.topCompletionsInto(kf, c.prev1, c.prev2, exactLimit, scratch.nextIds, scratch.nextScores)
                if (nExact >= 0) {
                    val idsBuf = scratch.nextIds
                    val scoresBuf = scratch.nextScores
                    for (t in 0 until nExact) {
                        val id = idsBuf[t]
                        val pos = lex.positionOf(id)
                        if (pos !in from until hi) continue
                        val agg = aggFor(aggs, lex, l, id, pos)
                        if (l == 0) agg.preLp0 = scoresBuf[t]
                        else if (l == 1) agg.preLp1 = scoresBuf[t]
                        addCompletion(agg, cost, edits)
                    }
                    // Also include unigram top-k for exact prefix (cheap RMQ) so display surface groups stay complete.
                    val count = lex.topByUnigram(from, hi, kTop, topBuf)
                    for (t in 0 until count) {
                        val pos = topBuf[t]
                        for (g in 0 until lex.groupSize(pos)) {
                            addCompletion(aggFor(aggs, lex, l, lex.groupId(pos, g), pos), cost, edits)
                        }
                    }
                    continue
                }
            }
            val count = lex.topByUnigram(from, hi, kTop, topBuf)
            for (t in 0 until count) {
                val pos = topBuf[t]
                for (g in 0 until lex.groupSize(pos)) {
                    addCompletion(aggFor(aggs, lex, l, lex.groupId(pos, g), pos), cost, edits)
                }
            }
            val (succPos, succIds) = succPair ?: successors(lang, c, scratch).also { succPair = it }
            var j = lowerBound(succPos, from)
            while (j < succPos.size && succPos[j] < hi) {
                addCompletion(aggFor(aggs, lex, l, succIds[j], succPos[j]), cost, edits)
                j++
            }
        }
    }

    private fun addCompletion(agg: Agg, cost: Float, edits: Int) {
        if (cost < agg.complCost) {
            agg.complCost = cost
            agg.complEdits = edits
        }
    }

    private fun scoreLm(agg: Agg, ctx: List<LangContext>, logWeights: DoubleArray, terms: DoubleArray) {
        var best = Double.NEGATIVE_INFINITY
        var bestLang = 0
        var valid = false
        var listed = false
        val cross = shared.crossIds
        val resolvedPair = cross != null && langs.size == 2 && (agg.ids[0] >= 0 || agg.ids[1] >= 0)
        if (resolvedPair) {
            var id0 = agg.ids[0]
            var id1 = agg.ids[1]
            if (id0 < 0) {
                val cached = cross[1][id1]
                id0 = if (cached != UNCOMPUTED_ID) {
                    cached
                } else {
                    val found = langs[0].model.wordId(agg.surface)
                    cross[1][id1] = found
                    if (found >= 0) cross[0][found] = id1
                    found
                }
                agg.ids[0] = id0
            } else if (id1 < 0) {
                val cached = cross[0][id0]
                id1 = if (cached != UNCOMPUTED_ID) {
                    cached
                } else {
                    val found = langs[1].model.wordId(agg.surface)
                    cross[0][id0] = found
                    if (found >= 0) cross[1][found] = id0
                    found
                }
                agg.ids[1] = id1
            } else {
                if (cross[0][id0] == UNCOMPUTED_ID) cross[0][id0] = id1
                if (cross[1][id1] == UNCOMPUTED_ID) cross[1][id1] = id0
            }
        }
        for (l in langs.indices) {
            val lang = langs[l]
            var id = agg.ids[l]
            if (id < 0 && !resolvedPair) {
                id = lang.model.wordId(agg.surface)
                agg.ids[l] = id
            }
            if (id >= 0) {
                if (!valid) valid = lang.model.isValidWord(id)
                if (!listed) listed = lang.model.isListedWord(id)
            }
            val pre = when (l) {
                0 -> agg.preLp0
                1 -> agg.preLp1
                else -> Double.NaN
            }
            val lp = when {
                id < 0 -> config.oovLogProb
                !pre.isNaN() -> pre
                else -> {
                    val c = ctx[l]
                    lang.model.logProb(id, c.prev1, c.prev2)
                }
            }
            val t = logWeights[l] + lp
            terms[l] = t
            if (t > best) {
                best = t
                bestLang = l
            }
        }
        var sum = 0.0
        for (l in langs.indices) sum += exp(terms[l] - best)
        var logPmix = best + ln(sum)
        if (overlayIndex >= 0) {
            val overlay = personalOverlay!!
            var oid = agg.ids[overlayIndex]
            if (oid < 0) {
                oid = overlay.model.wordId(agg.surface)
                agg.ids[overlayIndex] = oid
            }
            if (oid >= 0) {
                // No language prior: a personal word is as likely in every language.
                logPmix = logAdd(logPmix, config.personalWordLogProb + overlay.logOffset(oid))
                agg.isPersonal = true
                valid = true
            }
        }
        agg.logPmix = logPmix
        agg.bestLang = bestLang
        agg.isValid = valid || agg.isPersonal
        agg.isListed = listed && !agg.isPersonal
    }

    /** Context-free log probability of [a] in the language mixture (needs [scoreLm] first, which fills the ids). */
    private fun unigramMix(a: Agg, logWeights: DoubleArray): Double {
        var best = Double.NEGATIVE_INFINITY
        val terms = DoubleArray(langs.size)
        for ((l, lang) in langs.withIndex()) {
            val id = a.ids[l]
            terms[l] = logWeights[l] + if (id >= 0) lang.model.unigramLogProb(id) else config.oovLogProb
            if (terms[l] > best) best = terms[l]
        }
        var sum = 0.0
        for (t in terms) sum += exp(t - best)
        return best + ln(sum)
    }

    /** How the typed key form relates to the vocabularies. */
    private enum class LiteralClass {
        /** A valid word of some language, a personal word or a protected literal. */
        VALID,
        /** In a vocabulary, but no surface of it is a valid word ("grea", "mischien"). */
        INVALID,
        /** In no vocabulary. */
        UNKNOWN,
    }

    /**
     * [offered] is false for blocked words: they keep their probability mass but are never the target. Words that
     * are not valid ([Agg.isValid]) keep their mass too and are never the target with [EngineConfig.validTargetsOnly];
     * a key form without any valid surface is not a correction candidate at all. [unknownScore] is the score of the
     * hypothesis "the user meant exactly this unknown string"; it competes for [LiteralClass.UNKNOWN] literals, and
     * for [LiteralClass.INVALID] ones decided like unknown words ([EngineConfig.invalidAsUnknown]), where the literal's
     * own vocabulary surfaces compete as full words too.
     */
    private fun decideAutocorrect(
        norm: String,
        kf: String,
        all: List<Agg>,
        literalClass: LiteralClass,
        unknownScore: Double,
        offered: (Agg) -> Boolean,
        logWeights: DoubleArray,
        literalBonus: Double = 0.0,
        inputHasUpper: Boolean = false,
        useTouches: Boolean = false,
    ): Agg? {
        if (!config.autocorrectEnabled) return null
        if (!TextFolding.isKeyLetters(norm) || kf.length < config.minAutocorrectLength) return null
        val full = all.filter { it.fullScore > Double.NEGATIVE_INFINITY }
        if (full.isEmpty()) return null
        val asUnknown = literalClass == LiteralClass.UNKNOWN ||
            (literalClass == LiteralClass.INVALID && config.invalidAsUnknown)
        val keepScore = if (asUnknown) unknownScore else Double.NEGATIVE_INFINITY
        var mx = keepScore
        for (a in full) if (a.fullScore > mx) mx = a.fullScore
        var sum = if (keepScore > Double.NEGATIVE_INFINITY) exp(keepScore - mx) else 0.0
        for (a in full) sum += exp(a.fullScore - mx)
        val lse = mx + ln(sum)
        val validOnly = config.validTargetsOnly
        val ctxTargetMinGain = config.contextValidTargetMinGain
        val short = kf.length <= config.shortInputLength
        val mass = HashMap<String, Double>()
        val bestSurface = HashMap<String, Agg>()
        val targetKeyForms = HashSet<String>()
        for (a in full) {
            mass[a.keyForm] = (mass[a.keyForm] ?: 0.0) + exp(a.fullScore - lse)
            if (short && config.shortMaxEdits2SameLengthOnly && a.fullEdits >= 2 && a.keyForm.length != kf.length) continue
            val contextEligible = !a.isValid && literalClass == LiteralClass.UNKNOWN &&
                ctxTargetMinGain > 0.0 && a.keyForm.length >= 5 && langs[a.bestLang].model.usesContext &&
                (a.logPmix - unigramMix(a, logWeights) >= ctxTargetMinGain)
            if (validOnly && !a.isValid && !contextEligible) continue
            targetKeyForms.add(a.keyForm)
            if (!offered(a)) continue
            val cur = bestSurface[a.keyForm]
            if (cur == null || a.fullScore > cur.fullScore) bestSurface[a.keyForm] = a
        }
        val bestOther = mass.entries.filter { it.key != kf && it.key in targetKeyForms }.maxByOrNull { it.value }
        if (!asUnknown) {
            val pLit = mass[kf] ?: 0.0
            // A valid word typed exactly is only replaced by another key form with correctValidWords (real-word
            // errors); other spellings of its own key form ("dont" -> "don't") are decided below either way.
            if (bestOther != null && (literalClass != LiteralClass.VALID || config.correctValidWords)) {
                val target = bestSurface[bestOther.key]
                var delta = when {
                    literalClass == LiteralClass.INVALID -> if (short) config.deltaInvalidShort else config.deltaInvalid
                    short -> config.deltaKnownShort
                    else -> config.deltaKnown
                }
                if (target != null && literalClass == LiteralClass.VALID) {
                    var litLm = Double.NEGATIVE_INFINITY
                    var litUni = Double.NEGATIVE_INFINITY
                    var litCost = INF
                    var listedAny = false
                    var allCapsOnly = true
                    var titleNameOnly = true
                    val litListedInLang = BooleanArray(langs.size)
                    for (a in full) {
                        if (a.keyForm != kf) continue
                        if (a.isListed) listedAny = true
                        for (l in langs.indices) {
                            val id = a.ids[l]
                            if (id >= 0 && langs[l].model.isListedWord(id)) litListedInLang[l] = true
                        }
                        if (a.isValid) {
                            if (!isAllCapsOnly(a)) allCapsOnly = false
                            if (!isTitleNameOnly(a)) titleNameOnly = false
                        }
                        if (a.logPmix > litLm) litLm = a.logPmix
                        val u = unigramMix(a, logWeights)
                        if (u > litUni) litUni = u
                        if (a.fullCost < litCost) litCost = a.fullCost
                    }
                    // Valid unlisted title-case proper names ("Daan") require a higher real-word margin when a curated
                    // word list is active (target.isListed), preventing repeat-insertion into function words ("dan").
                    if (config.validityAware && kf.length >= 4 && !listedAny && titleNameOnly && target.isListed &&
                        target.logPmix - litLm < config.deltaNameMaxLmGap
                    ) {
                        delta = maxOf(delta, config.deltaName)
                    }
                    if (config.deltaKnownLmSlope != 0.0) {
                        val sharedListed = listedAny && target.isListed && langs.indices.any { l ->
                            val tid = target.ids[l]
                            tid >= 0 && langs[l].model.isListedWord(tid) && litListedInLang[l]
                        }
                        val acronymEligible = config.acronymReliefEnabled && config.validityAware &&
                            !inputHasUpper && !listedAny && allCapsOnly && target.isListed
                        val cheap = target.fullCost - litCost <= config.deltaKnownLmMaxEditCost
                        if ((sharedListed || acronymEligible) && cheap) {
                            var gap = target.logPmix - litLm
                            if (config.deltaKnownUnigramGap) gap = minOf(gap, unigramMix(target, logWeights) - litUni)
                            gap -= config.deltaKnownLmOffset
                            if (gap > 0) {
                                delta = maxOf(minOf(delta, config.deltaKnownFloor), delta - config.deltaKnownLmSlope * gap)
                            }
                        }
                    }
                    // Genuine touch-boundary substitution on forward pass (helps end-of-sentence boundary slips).
                    if (useTouches && literalBonus <= 0.0 && config.touchAmbiguityDiscount > 0.0 &&
                        isSubstitution(kf, target.keyForm) && target.fullEdits == 1 &&
                        target.fullCost - litCost <= config.touchAmbiguityCost
                    ) {
                        delta = maxOf(minOf(delta, 2.5), delta - config.touchAmbiguityDiscount)
                    }
                }
                if (ln(bestOther.value) - ln(pLit) >= delta + literalBonus) return target
            }
            val top = bestSurface[kf] ?: return null
            if (top.surface == norm) return null
            // The typed spelling is not a word ("dont" when only "don't" exists): use the key form's best surface.
            val own = full.firstOrNull { it.surface == norm } ?: return top
            // An invalid vocabulary spelling ("ruine" vs valid "ruïne") switches immediately unless protected by literalBonus.
            if (config.validityAware && !own.isValid && top.isValid) {
                var others = 0.0
                for (a in full) if (a.keyForm == kf && a !== own && a.isValid) others += exp(a.fullScore - own.fullScore)
                return if (others > 0.0 && ln(others) >= literalBonus) top else null
            }
            var others = 0.0
            for (a in full) if (a.keyForm == kf && a !== own) others += exp(a.fullScore - own.fullScore)
            val switchMargin = if (config.validityAware && !own.isListed && top.isListed) {
                config.surfaceSwitchMarginUnlisted
            } else {
                config.surfaceSwitchMargin
            }
            return if (others > 0.0 && ln(others) >= switchMargin + literalBonus) top else null
        }
        if (bestOther == null || kf.length < config.minUnknownAutocorrectLength) return null
        // Words that start with exactly the typed letters explain them as well (an unfinished word, or an unknown
        // word with a known stem), so they compete with corrections: "consi" must not become "condo".
        // The target's own completion supports it rather than competing ("grea" -> "great") with
        // prefixMassExcludesTarget.
        val skipOwn = if (config.prefixMassExcludesTarget) bestOther.key else null
        var prefixMass = 0.0
        for (a in all) {
            if (a.complEdits == 0 && a.complScore > Double.NEGATIVE_INFINITY && a.keyForm.length > kf.length &&
                a.keyForm.startsWith(kf) && a.keyForm != skipOwn && (!validOnly || a.isValid)
            ) {
                prefixMass += exp(a.complScore - lse)
            }
        }
        val tau = if (short) config.tauUnknownShort else config.tauUnknown
        return if (bestOther.value / (1.0 + config.prefixMassScale * prefixMass) >= tau) bestSurface[bestOther.key] else null
    }

    private fun neuralContextVector(snap: ContextSnapshot, scratch: EngineScratch): FloatArray? {
        val r = shared.reranker ?: return null
        snap.neuralH?.let { return it }
        var domIdx = 0
        var domW = snap.rawWeights[0]
        for (i in 1 until snap.rawWeights.size) {
            if (snap.rawWeights[i] > domW) {
                domW = snap.rawWeights[i]
                domIdx = i
            }
        }
        val bosTok = if (domW >= 0.55) {
            when (langs[domIdx].model.language) {
                "nl" -> NeuralReranker.BOS_NL_ID
                "en" -> NeuralReranker.BOS_EN_ID
                else -> NeuralReranker.BOS_ID
            }
        } else {
            NeuralReranker.BOS_ID
        }
        val words = snap.context.words
        val maxWords = r.maxCtx - 1
        val start = maxOf(0, words.size - maxWords)
        val tokBuf = if (scratch.neuralTokens.size >= r.maxCtx) {
            scratch.neuralTokens
        } else {
            IntArray(r.maxCtx).also { scratch.neuralTokens = it }
        }
        var len = 0
        tokBuf[len++] = bosTok
        for (i in start until words.size) {
            tokBuf[len++] = r.tokenId(TextFolding.normalizeWord(words[i]))
        }
        val h = r.encodeContext(tokBuf, len).copyOf()
        snap.neuralH = h
        return h
    }

    private fun neuralIdOf(a: Agg): Int {
        val maps = shared.neuralMaps ?: return NeuralReranker.UNK_ID
        for (l in langs.indices) {
            val id = a.ids[l]
            if (id >= 0) {
                val nid = maps[l][id].toInt() and 0xFFFF
                if (nid != NeuralReranker.UNK_ID) return nid
            }
        }
        return NeuralReranker.UNK_ID
    }

    private fun rerankCompletions(
        h: FloatArray,
        all: List<Agg>,
        maxCands: Int,
        beta: Double,
        scratch: EngineScratch,
    ): Boolean {
        val r = shared.reranker ?: return false
        scratch.ensureRerank(maxCands)
        val idxBuf = scratch.rerankIdx
        val gBuf = scratch.rerankG
        val zBuf = scratch.rerankZ
        val invTemp = 1.0 / config.neuralTemperature.coerceAtLeast(1e-3)
        var count = 0
        var scanned = 0
        var maxG = Double.NEGATIVE_INFINITY
        var maxZ = Double.NEGATIVE_INFINITY
        for (i in all.indices) {
            val a = all[i]
            if (a.complEdits != 0 || a.complScore <= Double.NEGATIVE_INFINITY) continue
            if (scanned >= maxCands) break
            scanned++
            val nid = neuralIdOf(a)
            if (nid == NeuralReranker.UNK_ID) continue
            val z = r.scoreCandidate(h, nid).toDouble() * invTemp
            if (z.isNaN()) continue
            val g = a.logPmix
            idxBuf[count] = i
            gBuf[count] = g
            zBuf[count] = z
            if (g > maxG) maxG = g
            if (z > maxZ) maxZ = z
            count++
        }
        if (count < 2) return false
        if (config.neuralCenteredMode) {
            var sumZ = 0.0
            for (k in 0 until count) sumZ += zBuf[k]
            val meanZ = sumZ / count
            for (k in 0 until count) {
                val a = all[idxBuf[k]]
                val delta = beta * (zBuf[k] - meanZ)
                a.complScore += delta
                a.isCompletion = a.complScore > a.fullScore
                a.score = max(a.fullScore, a.complScore)
            }
        } else {
            var sumG = 0.0
            var sumZ = 0.0
            for (k in 0 until count) {
                sumG += exp(gBuf[k] - maxG)
                sumZ += exp(zBuf[k] - maxZ)
            }
            val lseG = maxG + ln(sumG)
            val lseZ = maxZ + ln(sumZ)
            for (k in 0 until count) {
                val a = all[idxBuf[k]]
                val delta = beta * ((zBuf[k] - lseZ) - (gBuf[k] - lseG))
                a.complScore += delta
                a.isCompletion = a.complScore > a.fullScore
                a.score = max(a.fullScore, a.complScore)
            }
        }
        return true
    }

    /**
     * Quick check before triggering a cold neural forward pass for autocorrect/revision:
     * - Protects unlisted valid words (names, slang, brands) and OOV literals from being overridden by in-vocab words.
     * - Avoids cold Transformer prefills on unambiguous clean words with no competing hypothesis within 7.0 nats.
     */
    private fun shouldRerankFullWords(all: List<Agg>, kf: String, alreadyComputed: Boolean): Boolean {
        var own: Agg? = null
        var bestFull = Double.NEGATIVE_INFINITY
        var bestKf: String? = null
        for (i in all.indices) {
            val a = all[i]
            if (a.fullScore <= Double.NEGATIVE_INFINITY) continue
            if (a.keyForm == kf && (own == null || a.fullScore > own.fullScore)) own = a
            if (a.fullScore > bestFull) {
                bestFull = a.fullScore
                bestKf = a.keyForm
            }
        }
        if (bestKf == null) return false
        if (own != null) {
            // Never score against an unlisted valid word (proper name/slang), short invalid shorthand, or neural OOV.
            if (config.validityAware && !own.isListed && (own.isValid || kf.length <= config.shortInputLength)) return false
            if (neuralIdOf(own) == NeuralReranker.UNK_ID) return false
        } else if (kf.length <= config.shortInputLength) {
            // Leave short unknown slang/abbreviations ("ikr") to pure channel + n-gram thresholds.
            return false
        }
        if (alreadyComputed) return true
        // When h is cold, only pay for Transformer encoding if another key form competes within 7.0 nats of bestFull.
        val cutoff = bestFull - 7.0
        for (i in all.indices) {
            val a = all[i]
            if (a.fullScore >= cutoff && a.keyForm != bestKf) return true
        }
        return false
    }

    private fun rerankFullWords(
        h: FloatArray,
        kf: String,
        all: List<Agg>,
        maxCands: Int,
        beta: Double,
        alpha: Double,
        scratch: EngineScratch,
    ): Boolean {
        val r = shared.reranker ?: return false
        var own: Agg? = null
        var ownIdx = -1
        for (i in all.indices) {
            val a = all[i]
            if (a.fullScore > Double.NEGATIVE_INFINITY && a.keyForm == kf && (own == null || a.fullScore > own.fullScore)) {
                own = a
                ownIdx = i
            }
        }
        if (own != null) {
            if (config.validityAware && !own.isListed && (own.isValid || kf.length <= config.shortInputLength)) return false
            if (neuralIdOf(own) == NeuralReranker.UNK_ID) return false
        } else if (kf.length <= config.shortInputLength) {
            return false
        }
        scratch.ensureRerank(maxCands + 1)
        val idxBuf = scratch.rerankIdx
        val gBuf = scratch.rerankG
        val zBuf = scratch.rerankZ
        val invTemp = 1.0 / config.neuralTemperature.coerceAtLeast(1e-3)
        var count = 0
        var scanned = 0
        var maxG = Double.NEGATIVE_INFINITY
        var maxZ = Double.NEGATIVE_INFINITY
        var ownPos = -1
        for (i in all.indices) {
            val a = all[i]
            if (a.fullScore <= Double.NEGATIVE_INFINITY) continue
            if (scanned >= maxCands) break
            scanned++
            val nid = neuralIdOf(a)
            if (nid == NeuralReranker.UNK_ID) continue
            val z = r.scoreCandidate(h, nid).toDouble() * invTemp
            if (z.isNaN()) continue
            val g = a.logPmix
            if (i == ownIdx) ownPos = count
            idxBuf[count] = i
            gBuf[count] = g
            zBuf[count] = z
            if (g > maxG) maxG = g
            if (z > maxZ) maxZ = z
            count++
        }
        if (own != null && ownPos < 0) {
            val nid = neuralIdOf(own)
            val z = r.scoreCandidate(h, nid).toDouble() * invTemp
            if (!z.isNaN()) {
                val g = own.logPmix
                ownPos = count
                idxBuf[count] = ownIdx
                gBuf[count] = g
                zBuf[count] = z
                if (g > maxG) maxG = g
                if (z > maxZ) maxZ = z
                count++
            }
        }
        if (count < 2) return false
        if (config.neuralCenteredMode) {
            // Anchor delta at own's logit (for known listed literals) or maxZ (for unknown literals, delta <= 0)
            // so unknown brands/slang are never pushed over tauUnknown while real-word/typo candidates rerank cleanly.
            val anchor = if (ownPos >= 0) zBuf[ownPos] else maxZ
            val minDelta = if (ownPos >= 0) -1.5 else -0.75
            val maxDelta = if (ownPos >= 0) 1.0 else 0.0
            for (k in 0 until count) {
                val a = all[idxBuf[k]]
                val delta = (beta * (zBuf[k] - anchor)).coerceIn(minDelta, maxDelta)
                a.logPmix += delta
                a.fullScore = a.logPmix - alpha * a.fullCost
                a.isCompletion = a.complScore > a.fullScore
                a.score = max(a.fullScore, a.complScore)
            }
        } else {
            var sumG = 0.0
            var sumZ = 0.0
            for (k in 0 until count) {
                sumG += exp(gBuf[k] - maxG)
                sumZ += exp(zBuf[k] - maxZ)
            }
            val lseG = maxG + ln(sumG)
            val lseZ = maxZ + ln(sumZ)
            for (k in 0 until count) {
                val a = all[idxBuf[k]]
                val delta = beta * ((zBuf[k] - lseZ) - (gBuf[k] - lseG))
                a.logPmix += delta
                a.fullScore = a.logPmix - alpha * a.fullCost
                a.isCompletion = a.complScore > a.fullScore
                a.score = max(a.fullScore, a.complScore)
            }
        }
        return true
    }

    private fun nextWord(
        snap: ContextSnapshot,
        ctx: List<LangContext>,
        logWeights: DoubleArray,
        weightMap: Map<String, Double>,
        isBlocked: ((String) -> Boolean)?,
        contextBoost: ((String) -> Double)? = null,
        scratch: EngineScratch = scratches.get(),
    ): SuggestResult {
        val r = shared.reranker
        val neuralBeta = if (snap.context.words.isEmpty() && snap.context.startsSentence) {
            config.neuralBosWeight
        } else {
            config.neuralNextWordWeight
        }
        val fetchLimit = if (r != null && config.neuralEnabled && neuralBeta > 0.0) {
            maxOf(config.nextWordCandidates, config.neuralNextWordCandidates)
        } else {
            config.nextWordCandidates
        }
        val aggs = HashMap<String, Agg>(maxOf(128, fetchLimit * 2))
        for (l in langs.indices) {
            val lang = langs[l]
            val c = ctx[l]
            // A context-free model would suggest the previous word again ("ik" after "ik").
            val skip = if (!lang.model.usesContext && c.prev1 >= 0 && c.prev1 != lang.model.bosId) c.prev1 else -1
            val limit = fetchLimit + if (skip >= 0) 1 else 0
            scratch.ensureNext(limit)
            val count = lang.model.topNextInto(c.prev1, c.prev2, limit, scratch.nextIds, scratch.nextScores)
            val idsBuf = scratch.nextIds
            val scoresBuf = scratch.nextScores
            val lex = lang.lexicon
            for (i in 0 until count) {
                val id = idsBuf[i]
                if (id == skip) continue
                val pos = lex.positionOf(id)
                if (pos < 0) continue
                val agg = aggFor(aggs, lex, l, id, pos)
                if (l == 0) agg.preLp0 = scoresBuf[i]
                else if (l == 1) agg.preLp1 = scoresBuf[i]
            }
        }
        val all = ArrayList<Agg>(aggs.size)
        val terms = scratch.terms
        for (a in aggs.values) {
            scoreLm(a, ctx, logWeights, terms)
            if (contextBoost != null) a.logPmix += contextBoost(a.surface).coerceAtLeast(0.0)
            a.score = a.logPmix
            all.add(a)
        }
        all.sortWith(compareByDescending<Agg> { it.score }.thenBy { it.surface })
        if (r != null && config.neuralEnabled && neuralBeta > 0.0 && all.size >= 2) {
            val h = neuralContextVector(snap, scratch)
            if (h != null) {
                val beta = neuralBeta
                val maxCands = minOf(all.size, config.neuralNextWordCandidates.coerceAtLeast(2))
                scratch.ensureRerank(maxCands)
                val idxBuf = scratch.rerankIdx
                val gBuf = scratch.rerankG
                val zBuf = scratch.rerankZ
                val invTemp = 1.0 / config.neuralTemperature.coerceAtLeast(1e-3)
                var count = 0
                var maxG = Double.NEGATIVE_INFINITY
                var maxZ = Double.NEGATIVE_INFINITY
                for (i in 0 until maxCands) {
                    val a = all[i]
                    val nid = neuralIdOf(a)
                    if (nid == NeuralReranker.UNK_ID) continue
                    val z = r.scoreCandidate(h, nid).toDouble() * invTemp
                    if (z.isNaN()) continue
                    val g = a.score
                    idxBuf[count] = i
                    gBuf[count] = g
                    zBuf[count] = z
                    if (g > maxG) maxG = g
                    if (z > maxZ) maxZ = z
                    count++
                }
                if (count >= 2) {
                    if (config.neuralCenteredMode) {
                        var sumZ = 0.0
                        for (k in 0 until count) sumZ += zBuf[k]
                        val meanZ = sumZ / count
                        for (k in 0 until count) {
                            val a = all[idxBuf[k]]
                            a.score += beta * (zBuf[k] - meanZ)
                        }
                    } else {
                        var sumG = 0.0
                        var sumZ = 0.0
                        for (k in 0 until count) {
                            sumG += exp(gBuf[k] - maxG)
                            sumZ += exp(zBuf[k] - maxZ)
                        }
                        val lseG = maxG + ln(sumG)
                        val lseZ = maxZ + ln(sumZ)
                        for (k in 0 until count) {
                            val a = all[idxBuf[k]]
                            a.score += beta * ((zBuf[k] - lseZ) - (gBuf[k] - lseG))
                        }
                    }
                    all.sortWith(compareByDescending<Agg> { it.score }.thenBy { it.surface })
                }
            }
        }
        val mx = all.firstOrNull()?.score ?: 0.0
        val lse = mx + ln(all.sumOf { exp(it.score - mx) }.coerceAtLeast(Double.MIN_VALUE))
        val dropInvalid = config.dropInvalidSuggestions
        val offered = all.filter { (isBlocked == null || !isBlocked(it.surface)) && (!dropInvalid || it.isValid) }
        val candidates = offered.take(config.maxCandidates).map { a ->
            val lp = a.score - lse
            Candidate(
                word = a.surface, keyForm = a.keyForm, language = langs[a.bestLang].model.language,
                kind = CandidateKind.NEXT_WORD, logPosterior = lp, prob = exp(lp), editCost = 0.0, edits = 0,
                isCapitalized = isCapitalized(a), isPersonal = a.isPersonal, displayForm = displayForm(a),
            )
        }
        return SuggestResult("", "", candidates, null, null, false, weightMap, config)
    }

    companion object {
        private const val INF = 1e9f
        private const val UNCOMPUTED_ID = -2
        private const val CONTEXT_CACHE_SLOTS = 4

        private val NO_SUCCESSORS = IntArray(0) to IntArray(0)

        private fun buildLanguages(models: List<WordLanguageModel>): List<Lang> {
            require(models.isNotEmpty()) { "PredictionEngine needs at least one language model" }
            return models.map { Lang(it, Lexicon.build(it)) }
        }

        /**
         * An engine over already built lexicons (index 0 = primary language, at least one), each with its own model
         * ([Lexicon.model]). Cheap: nothing is sorted, so lexicons built once with [Lexicon.build] can serve any
         * number of engines and language orders.
         */
        fun fromLexicons(
            lexicons: List<Lexicon>,
            spatial: SpatialModel = SpatialModel.qwerty(),
            config: EngineConfig = EngineConfig(),
            personalOverlay: PersonalOverlay? = null,
            reranker: NeuralReranker? = null,
        ): PredictionEngine {
            require(lexicons.isNotEmpty()) { "PredictionEngine needs at least one language model" }
            return PredictionEngine(Languages(lexicons.map { Lang(it.model, it) }, reranker), spatial, config, personalOverlay)
        }

        private fun logAdd(a: Double, b: Double): Double {
            if (a == Double.NEGATIVE_INFINITY) return b
            if (b == Double.NEGATIVE_INFINITY) return a
            val m = max(a, b)
            return m + ln(exp(a - m) + exp(b - m))
        }

        private fun lowerBound(a: IntArray, key: Int): Int {
            var lo = 0
            var hi = a.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (a[mid] < key) lo = mid + 1 else hi = mid
            }
            return lo
        }
    }
}
