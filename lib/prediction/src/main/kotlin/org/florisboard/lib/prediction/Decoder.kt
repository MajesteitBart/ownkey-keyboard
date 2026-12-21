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

/**
 * Per-input channel costs: `cost(i, c)` is `-ln P(typed position i | intended letter c)` from either the key-code
 * confusion model or the touch point of position [i]. [input] is the typed key form (normally `a`-`z`); edits are
 * counted against it.
 */
class Channel private constructor(
    val input: String,
    internal val costs: FloatArray,
    internal val floorCost: Float,
    /** Costs come from touch points rather than key codes. */
    val usesTouches: Boolean,
) {
    val length: Int get() = input.length

    /** Cost of explaining typed position [i] by intended letter [c]. */
    fun cost(i: Int, c: Char): Float {
        val k = c - 'a'
        if (k in 0 until SpatialModel.KEYS) return costs[i * SpatialModel.KEYS + k]
        return if (input[i] == c) 0f else floorCost
    }

    /** Cost of reading the input as typed (every position explained by its own letter). */
    val literalCost: Float = (0 until input.length).fold(0f) { acc, i -> acc + cost(i, input[i]) }

    /** `posMin[i]` = lower bound on the cost of explaining typed position `i` by any letter. */
    internal val posMin: FloatArray = FloatArray(input.length) { i ->
        if (SpatialModel.keyIndex(input[i]) < 0) {
            0f
        } else {
            var m = Float.MAX_VALUE
            for (k in 0 until SpatialModel.KEYS) m = minOf(m, costs[i * SpatialModel.KEYS + k])
            m
        }
    }

    /** `suffixMin[i]` = lower bound on the cost of explaining positions `i until length`. */
    internal val suffixMin: FloatArray = FloatArray(input.length + 1).also { s ->
        for (i in input.length - 1 downTo 0) s[i] = s[i + 1] + posMin[i]
    }

    /** `suffixLiteral[i]` = exact cost of matching positions `i until length` with zero edits. */
    internal val suffixLiteral: FloatArray = FloatArray(input.length + 1).also { s ->
        for (i in input.length - 1 downTo 0) s[i] = s[i + 1] + cost(i, input[i])
    }

    companion object {
        /**
         * Builds the channel for [keyForm]. When [touches] has one point per character, the touch model is used,
         * otherwise the key-code model.
         */
        fun build(keyForm: String, spatial: SpatialModel, touches: List<TouchPoint>?): Channel {
            val n = keyForm.length
            val costs = FloatArray(n * SpatialModel.KEYS)
            val useTouches = touches != null && touches.size == n
            for (i in 0 until n) {
                val off = i * SpatialModel.KEYS
                val t = SpatialModel.keyIndex(keyForm[i])
                when {
                    useTouches && t >= 0 -> spatial.touchCosts(touches[i], costs, off)
                    t >= 0 -> for (k in 0 until SpatialModel.KEYS) costs[off + k] = spatial.keyCost(k, t)
                    else -> costs.fill(spatial.floorCost, off, off + SpatialModel.KEYS)
                }
            }
            return Channel(keyForm, costs, spatial.floorCost, useTouches)
        }
    }
}

/**
 * Output of one [Decoder.decode] call: full-word hits (input consumed exactly at a word end) and completion
 * subtrees (input consumed inside a node; every word below it is a completion with the node's cost).
 */
class DecodeResult {
    var fullCount = 0
        private set
    var fullPos = IntArray(64)
        private set
    var fullCost = FloatArray(64)
        private set
    var fullEdits = IntArray(64)
        private set

    var subtreeCount = 0
        private set
    var subLo = IntArray(64)
        private set
    var subHi = IntArray(64)
        private set
    var subDepth = IntArray(64)
        private set
    var subOwnWord = BooleanArray(64)
        private set
    var subCost = FloatArray(64)
        private set
    var subEdits = IntArray(64)
        private set

    /** Trie nodes whose DP row was computed (search effort). */
    var nodesVisited = 0
        internal set

    fun clear() {
        fullCount = 0
        subtreeCount = 0
        nodesVisited = 0
    }

    internal fun addFull(pos: Int, cost: Float, edits: Int) {
        if (fullCount == fullPos.size) {
            val n = fullPos.size * 2
            fullPos = fullPos.copyOf(n); fullCost = fullCost.copyOf(n); fullEdits = fullEdits.copyOf(n)
        }
        fullPos[fullCount] = pos; fullCost[fullCount] = cost; fullEdits[fullCount] = edits
        fullCount++
    }

    internal fun addSubtree(lo: Int, hi: Int, depth: Int, ownWord: Boolean, cost: Float, edits: Int) {
        if (subtreeCount == subLo.size) {
            val n = subLo.size * 2
            subLo = subLo.copyOf(n); subHi = subHi.copyOf(n); subDepth = subDepth.copyOf(n)
            subOwnWord = subOwnWord.copyOf(n); subCost = subCost.copyOf(n); subEdits = subEdits.copyOf(n)
        }
        subLo[subtreeCount] = lo; subHi[subtreeCount] = hi; subDepth[subtreeCount] = depth
        subOwnWord[subtreeCount] = ownWord; subCost[subtreeCount] = cost; subEdits[subtreeCount] = edits
        subtreeCount++
    }
}

/**
 * Weighted edit-distance search of a typed key form over a [Lexicon]'s virtual trie.
 *
 * One DP row per trie node holds, for typed prefix length `i` and edit count `e`, the cheapest cost of aligning
 * the node's prefix with `input[0, i)`. Operations: match or substitution (spatial cost; counts as an edit when
 * the typed letter differs), omission of an intended letter (cheaper when it repeats the previous letter),
 * insertion of an extra typed letter (generic, or a repeat tap aimed at the previous intended letter plus its
 * spatial cost) and adjacent transposition (plus the spatial cost of both letters). Edits at the first letter pay
 * [EngineConfig.firstLetterPenalty] (substitutions only in key-code mode). Rows are limited to the band
 * `|i - depth| <= maxEdits`, and a subtree is pruned when no cell, plus a lower bound for the remaining input,
 * stays within [EngineConfig.maxChannelCost], and no transposition from the parent row (which skips this row) can
 * either.
 *
 * Stateless apart from the configuration; safe to share between threads.
 */
class Decoder(private val config: EngineConfig) {
    private val omission = config.omissionCost.toFloat()
    private val repeatOmission = config.repeatOmissionCost.toFloat()
    private val insertion = config.insertionCost.toFloat()
    private val repeatInsertion = config.repeatInsertionCost.toFloat()
    private val transposition = config.transpositionCost.toFloat()
    private val firstPenalty = config.firstLetterPenalty.toFloat()
    private val firstOmitPenalty = config.firstLetterOmissionPenalty.toFloat()
    private val firstInsertPenalty = config.firstLetterInsertionPenalty.toFloat()
    private val touchFirstThreshold = config.touchFirstLetterThreshold.toFloat()
    private val maxCost = config.maxChannelCost.toFloat()

    private val workspaces = ThreadLocal.withInitial { Workspace() }

    private class Workspace {
        var rows: Array<FloatArray> = emptyArray()
        var path: CharArray = CharArray(40)
        var rowHasK0: BooleanArray = BooleanArray(44)
        var rowLen: Int = 0

        fun ensure(maxDepth: Int, needRowLen: Int) {
            if (path.size <= maxDepth) path = CharArray(maxDepth + 8)
            if (rowHasK0.size <= maxDepth) rowHasK0 = BooleanArray(maxDepth + 8)
            if (rows.size <= maxDepth || rowLen < needRowLen) {
                val depthCap = maxOf(rows.size, maxDepth + 4)
                val lenCap = maxOf(rowLen, needRowLen)
                rows = Array(depthCap) { FloatArray(lenCap) }
                rowLen = lenCap
            }
        }
    }

    /** Decodes [channel] against [lexicon] with at most [maxEdits] edits into [out] (cleared first). */
    fun decode(
        lexicon: Lexicon,
        channel: Channel,
        maxEdits: Int,
        out: DecodeResult,
        includeSubtrees: Boolean = true,
        maxCostAtMaxEdit: Float = maxCost,
        maxSubtreeEdits: Int = maxEdits,
        maxCostOverride: Float = maxCost,
        maxSubtreeCost: Float = maxCostOverride,
        maxDepthOverride: Int = -1,
        sameLengthAtMaxEdit: Boolean = false,
    ) {
        out.clear()
        if (channel.length == 0 || lexicon.size == 0) return
        val e = maxEdits.coerceAtLeast(0)
        val n = channel.length
        val w = e + 1
        val maxDepth = if (maxDepthOverride >= 0) minOf(n + e, maxDepthOverride) else n + e
        val ws = workspaces.get()
        ws.ensure(maxDepth, (n + 1) * w)
        val budget = minOf(maxCost, maxCostOverride)
        Search(
            lexicon, channel, e, out, includeSubtrees, budget, minOf(budget, maxCostAtMaxEdit),
            minOf(budget, maxSubtreeCost), maxSubtreeEdits.coerceAtMost(e), maxDepth, sameLengthAtMaxEdit,
            ws.rows, ws.path, ws.rowHasK0,
        ).run()
    }

    private inner class Search(
        private val lex: Lexicon,
        private val ch: Channel,
        private val e: Int,
        private val out: DecodeResult,
        private val includeSubtrees: Boolean,
        private val budget: Float,
        private val maxCostMaxEdit: Float,
        private val maxSubCost: Float,
        private val maxSubtreeEdits: Int,
        private val maxDepth: Int,
        private val sameLengthAtMaxEdit: Boolean,
        private val rows: Array<FloatArray>,
        private val path: CharArray,
        private val rowHasK0: BooleanArray,
    ) {
        private val n = ch.length
        private val input = ch.input
        private val chCosts = ch.costs
        private val chFloor = ch.floorCost
        private val usesTouches = ch.usesTouches
        private val lit0Cost = ch.cost(0, input[0])
        private val w = e + 1
        private val minFullLen = n - e
        private val suffixMin = ch.suffixMin
        private val suffixLiteral = ch.suffixLiteral
        private val posMin = ch.posMin
        private val inputCharMask: Int = run {
            var m = 0
            for (k in 0 until n) {
                val ck = input[k] - 'a'
                if (ck in 0 until SpatialModel.KEYS) m = m or (1 shl ck)
                else m = m or NON_ASCII_TRANS_BIT
            }
            m
        }
        private var cellCost = 0f
        private var cellEdits = 0
        /** Packed `(hasNonAsciiTrans shl 26) or asciiMask` computed once per parent node before its children. */
        private var curTransMask = 0

        fun run() {
            val root = rows[0]
            root.fill(INF, 0, (n + 1) * w)
            root[0] = 0f
            rowHasK0[0] = true
            for (i in 1..minOf(n, e)) {
                root[i * w + i] = root[(i - 1) * w + i - 1] + insertion + (if (i == 1) firstInsertPenalty else 0f)
            }
            val transMask = computeTransMask(1, root)
            val rc = lex.rootChar
            val rl = lex.rootLo
            val rh = lex.rootHi
            for (r in rc.indices) {
                val start = rl[r]
                val end = rh[r]
                if (!includeSubtrees && end - start == 1) {
                    val kl = lex.keyLength(start)
                    if (kl > maxDepth || kl < minFullLen) continue
                }
                curTransMask = transMask
                when (computeRow(1, rc[r])) {
                    ROW_CONTINUE -> visitDepth1(r, start, end)
                    ROW_EXACT_ONLY -> finishExactOnly(1, start, end, INF)
                }
            }
        }

        /**
         * Precomputes once per parent row `p1` (depth `d - 1`) which child letters `c` at depth `d` could allow a
         * transposition at depth `d + 1` within `maxCost`. Bits `0..25` correspond to `'a'..'z'`; bit `26` is set if
         * any non-`a..z` letter could qualify. Replaces up to 26 per-child scans with one bit test.
         */
        private fun computeTransMask(d: Int, p1: FloatArray): Int {
            if (e == 0 || d >= maxDepth || n < 2) return 0
            val iLo = maxOf(0, d - 1 - e)
            val iHi = minOf(n - 2, d - 1 + e)
            val dPen = transposition + (if (d == 1) firstPenalty else 0f)
            val maxC = budget
            val maxCe = maxCostMaxEdit
            val p1HasK0 = e != 2 || rowHasK0[d - 1]
            var mask = 0
            for (i in iLo..iHi) {
                val base = i * w
                // Case 1: c == input[i + 1] (baseTransEdit = 1, maxK = e - 1)
                val maxK1 = e - 1
                val minK1 = if (p1HasK0) 0 else 1
                if (minK1 <= maxK1) {
                    var c1Loaded = false
                    var c1Key = 0
                    var c1Cost = 0f
                    var c0Cost = 0f
                    for (k in minK1..maxK1) {
                        val pv = p1[base + k]
                        if (pv > maxC) continue
                        if (!c1Loaded) {
                            val c1 = input[i + 1]
                            c1Key = c1 - 'a'
                            c1Cost = charCost(i + 1, c1, c1Key)
                            val c0 = input[i]
                            c0Cost = charCost(i, c0, c0 - 'a')
                            c1Loaded = true
                        }
                        val ok = if (k < maxK1) {
                            pv + dPen + posMin[i] + c1Cost + suffixMin[i + 2] <= maxC
                        } else {
                            pv + dPen + c0Cost + c1Cost + suffixLiteral[i + 2] <= maxCe
                        }
                        if (ok) {
                            mask = mask or (if (c1Key in 0 until SpatialModel.KEYS) (1 shl c1Key) else NON_ASCII_TRANS_BIT)
                            break
                        }
                    }
                }
                // Case 2: c != input[i + 1] (baseTransEdit = 2, maxK = e - 2)
                if (e >= 2 && (p1HasK0 || e > 2)) {
                    val maxK2 = e - 2
                    val minK2 = if (p1HasK0) 0 else 1
                    var maxBudget = -1f
                    var c0Cost = -1f
                    for (k in minK2..maxK2) {
                        val pv = p1[base + k]
                        if (pv > maxC) continue
                        val rem = if (k < maxK2) {
                            maxC - (pv + dPen + posMin[i] + suffixMin[i + 2])
                        } else {
                            if (c0Cost < 0f) {
                                val c0 = input[i]
                                c0Cost = charCost(i, c0, c0 - 'a')
                            }
                            maxCe - (pv + dPen + c0Cost + suffixLiteral[i + 2])
                        }
                        if (rem > maxBudget) maxBudget = rem
                    }
                    if (maxBudget >= posMin[i + 1]) {
                        val off = (i + 1) * SpatialModel.KEYS
                        for (ck in 0 until SpatialModel.KEYS) {
                            if (chCosts[off + ck] <= maxBudget) mask = mask or (1 shl ck)
                        }
                        if (chFloor <= maxBudget) mask = mask or NON_ASCII_TRANS_BIT
                    }
                }
            }
            return mask
        }

        private fun canTransChild(cKey: Int): Boolean {
            return if (cKey in 0 until SpatialModel.KEYS) {
                (curTransMask and (1 shl cKey)) != 0
            } else {
                (curTransMask and NON_ASCII_TRANS_BIT) != 0
            }
        }

        private fun bestAtEnd(row: FloatArray) {
            var best = INF
            var edits = 0
            val base = n * w
            for (k in 0 until w) {
                val v = row[base + k]
                val cap = if (k == e) maxCostMaxEdit else budget
                if (v <= cap && v < best) {
                    best = v
                    edits = k
                }
            }
            cellCost = best
            cellEdits = edits
        }

        /**
         * All remaining alignments below depth [d] have zero edits left (`k == e`) and no transposition from `p1` can
         * survive, so every surviving cell `(i, e)` can only continue by matching `input[i until n]` verbatim.
         * Resolves the entire subtree with one binary-search narrowing per surviving `i` instead of recursing.
         */
        private fun finishExactOnly(d: Int, lo: Int, hi: Int, ancestorCompletion: Float) {
            val row = rows[d]
            val ownWord = lex.keyLength(lo) == d
            var ancestor = ancestorCompletion
            val allowSub = includeSubtrees && e <= maxSubtreeEdits
            if (d + e >= n) {
                bestAtEnd(row)
                if (cellCost <= budget) {
                    if (ownWord && (!sameLengthAtMaxEdit || cellEdits < e || d == n)) out.addFull(lo, cellCost, cellEdits)
                    if (includeSubtrees && cellEdits <= maxSubtreeEdits && cellCost <= maxSubCost && cellCost < ancestor - 1e-4f) {
                        if (hi - lo > (if (ownWord) 1 else 0)) out.addSubtree(lo, hi, d, ownWord, cellCost, cellEdits)
                        ancestor = cellCost
                    }
                }
            }
            if (d >= maxDepth) return
            val iLo = if (sameLengthAtMaxEdit) d else maxOf(0, d - e)
            val iHi = if (sameLengthAtMaxEdit) minOf(n - 1, d) else minOf(n - 1, d + e)
            // Process shortest suffixes first (largest i -> shallowest target depth).
            for (i in iHi downTo iLo) {
                val targetDepth = d + (n - i)
                if (targetDepth > maxDepth) break
                val c0 = row[i * w + e]
                val finalCost = c0 + suffixLiteral[i]
                if (finalCost > maxCostMaxEdit) continue
                val needSub = allowSub && finalCost <= maxSubCost && finalCost < ancestor - 1e-4f
                val packed = lex.matchSuffixPacked(lo, hi, d, input, i, n, needUpperBound = needSub)
                val sLo = (packed ushr 32).toInt()
                val sHi = packed.toInt()
                if (sLo >= sHi) continue
                val sOwn = lex.keyLength(sLo) == targetDepth
                if (sOwn) out.addFull(sLo, finalCost, e)
                if (needSub && sHi - sLo > (if (sOwn) 1 else 0)) {
                    out.addSubtree(sLo, sHi, targetDepth, sOwn, finalCost, e)
                }
            }
        }

        private fun visitDepth1(r: Int, lo: Int, hi: Int) {
            val ownWord = lex.keyLength(lo) == 1
            var ancestor = INF
            if (1 + e >= n) {
                bestAtEnd(rows[1])
                if (cellCost <= budget) {
                    if (ownWord) out.addFull(lo, cellCost, cellEdits)
                    if (includeSubtrees && cellEdits <= maxSubtreeEdits && cellCost <= maxSubCost && cellCost < ancestor - 1e-4f) {
                        if (hi - lo > (if (ownWord) 1 else 0)) out.addSubtree(lo, hi, 1, ownWord, cellCost, cellEdits)
                        ancestor = cellCost
                    }
                }
            }
            if (1 >= maxDepth) return
            val transMask = computeTransMask(2, rows[1])
            val dc = lex.d1Char
            val dl = lex.d1Lo
            val dh = lex.d1Hi
            val from = lex.d1Start[r]
            val to = lex.d1Start[r + 1]
            for (idx in from until to) {
                val start = dl[idx]
                val end = dh[idx]
                if (!includeSubtrees && end - start == 1) {
                    val kl = lex.keyLength(start)
                    if (kl > maxDepth || kl < minFullLen) continue
                }
                curTransMask = transMask
                when (computeRow(2, dc[idx])) {
                    ROW_CONTINUE -> visitDepth2(idx, start, end, ancestor)
                    ROW_EXACT_ONLY -> finishExactOnly(2, start, end, ancestor)
                }
            }
        }

        private fun visitDepth2(e1: Int, lo: Int, hi: Int, ancestorCompletion: Float) {
            val ownWord = lex.keyLength(lo) == 2
            var ancestor = ancestorCompletion
            if (2 + e >= n) {
                bestAtEnd(rows[2])
                if (cellCost <= budget) {
                    if (ownWord) out.addFull(lo, cellCost, cellEdits)
                    if (includeSubtrees && cellEdits <= maxSubtreeEdits && cellCost <= maxSubCost && cellCost < ancestor - 1e-4f) {
                        if (hi - lo > (if (ownWord) 1 else 0)) out.addSubtree(lo, hi, 2, ownWord, cellCost, cellEdits)
                        ancestor = cellCost
                    }
                }
            }
            if (2 >= maxDepth) return
            val transMask = computeTransMask(3, rows[2])
            val d2c = lex.d2Char
            val d2l = lex.d2Lo
            val d2h = lex.d2Hi
            val from = lex.d2Start[e1]
            val to = lex.d2Start[e1 + 1]
            for (idx in from until to) {
                val start = d2l[idx]
                val end = d2h[idx]
                if (!includeSubtrees && end - start == 1) {
                    val kl = lex.keyLength(start)
                    if (kl > maxDepth || kl < minFullLen) continue
                }
                curTransMask = transMask
                when (computeRow(3, d2c[idx])) {
                    ROW_CONTINUE -> visit(3, start, end, ancestor)
                    ROW_EXACT_ONLY -> finishExactOnly(3, start, end, ancestor)
                }
            }
        }

        private fun visit(d: Int, lo: Int, hi: Int, ancestorCompletion: Float) {
            val ownWord = lex.keyLength(lo) == d
            var ancestor = ancestorCompletion
            if (d + e >= n) {
                bestAtEnd(rows[d])
                if (cellCost <= budget) {
                    if (ownWord) out.addFull(lo, cellCost, cellEdits)
                    if (includeSubtrees && cellEdits <= maxSubtreeEdits && cellCost <= maxSubCost && cellCost < ancestor - 1e-4f) {
                        if (hi - lo > (if (ownWord) 1 else 0)) out.addSubtree(lo, hi, d, ownWord, cellCost, cellEdits)
                        ancestor = cellCost
                    }
                }
            }
            if (d >= maxDepth) return
            val transMask = computeTransMask(d + 1, rows[d])
            var start = if (ownWord) lo + 1 else lo
            while (start < hi) {
                val c = lex.charAt(start, d)
                val end = lex.upperBoundChar(start, hi, d, c)
                if (!includeSubtrees && end - start == 1) {
                    val kl = lex.keyLength(start)
                    if (kl > maxDepth || kl < minFullLen) {
                        start = end
                        continue
                    }
                }
                curTransMask = transMask
                when (computeRow(d + 1, c)) {
                    ROW_CONTINUE -> visit(d + 1, start, end, ancestor)
                    ROW_EXACT_ONLY -> finishExactOnly(d + 1, start, end, ancestor)
                }
                start = end
            }
        }

        private fun charCost(i: Int, c: Char, cKey: Int): Float {
            if (cKey in 0 until SpatialModel.KEYS) return chCosts[i * SpatialModel.KEYS + cKey]
            return if (input[i] == c) 0f else chFloor
        }

        private fun computeRow(d: Int, c: Char): Int {
            return when (e) {
                2 -> computeRowE2(d, c)
                1 -> computeRowE1(d, c)
                else -> computeRowGeneric(d, c)
            }
        }

        /** Specialized unrolled DP row for `e == 2` (`w == 3`): no inner k-loop, i == 0 peeled out. */
        private fun computeRowE2(d: Int, c: Char): Int {
            if (!rowHasK0[d - 1]) {
                if (d < 2 || !rowHasK0[d - 2] || (d == 2 && (n < 2 || (c != input[0] && path[0] != input[1])))) {
                    return computeRowE2FromK1(d, c)
                }
            }
            out.nodesVisited++
            val cur = rows[d]
            val p1 = rows[d - 1]
            val p2 = if (d >= 2) rows[d - 2] else null
            path[d - 1] = c
            val pc = if (d >= 2) path[d - 2] else '\u0000'
            val cKey = c - 'a'
            val pcKey = pc - 'a'
            val omit = (if (d >= 2 && c == pc) repeatOmission else omission) + (if (d == 1) firstOmitPenalty else 0f)
            val iLo = maxOf(0, d - 2)
            val iHi = minOf(n, d + 2)
            if (iLo > 0) {
                val g = (iLo - 1) * 3
                cur[g] = INF; cur[g + 1] = INF; cur[g + 2] = INF
            }
            if (iHi < n) {
                val g = (iHi + 1) * 3
                cur[g] = INF; cur[g + 1] = INF; cur[g + 2] = INF
            }
            var hasK0 = false
            var hasEditBudget = false
            var hasZeroEdit = false
            val maxC = budget
            val maxC2 = maxCostMaxEdit
            var startI = iLo
            if (iLo == 0) {
                val b1 = p1[0] + omit
                val b2 = p1[1] + omit
                cur[0] = INF
                cur[1] = b1
                cur[2] = b2
                if (b1 + suffixMin[0] <= maxC) hasEditBudget = true
                if (!sameLengthAtMaxEdit && b2 + suffixLiteral[0] <= maxC2) hasZeroEdit = true
                startI = 1
            }
            val transBasePen = transposition + (if (d == 2) firstPenalty else 0f)
            val canTrans = p2 != null && c != pc
            for (i in startI..iHi) {
                val im1 = i - 1
                val subCost = if (cKey in 0 until SpatialModel.KEYS) chCosts[im1 * SpatialModel.KEYS + cKey]
                else if (input[im1] == c) 0f else chFloor
                val match = input[im1] == c
                val insCost = (if (i >= 2 && input[i - 2] == c) minOf(insertion, repeatInsertion + subCost) else insertion) +
                    (if (i == 1) firstInsertPenalty else 0f)
                val firstSubPen = if (d == 1 && i == 1 && !match && (!usesTouches || (touchFirstThreshold > 0f && subCost > lit0Cost + touchFirstThreshold))) {
                    firstPenalty
                } else {
                    0f
                }
                val base = i * 3
                val prevBase = base - 3

                // k = 0: only exact match
                val b0 = if (match) p1[prevBase] + subCost else INF
                if (b0 <= maxC) hasK0 = true

                // k = 1: omit from p1[i,0], sub from p1[i-1, 1-subEdit], ins from cur[i-1,0], or transEdit==1 from p2[i-2,0]
                var b1 = p1[base] + omit
                val sub1 = if (match) p1[prevBase + 1] + subCost
                else p1[prevBase] + subCost + firstSubPen
                if (sub1 < b1) b1 = sub1
                val ins1 = cur[prevBase] + insCost
                if (ins1 < b1) b1 = ins1

                // k = 2: omit from p1[i,1], sub from p1[i-1, 2-subEdit], ins from cur[i-1,1], or trans
                var b2 = p1[base + 1] + omit
                val sub2 = if (match) p1[prevBase + 2] + subCost
                else p1[prevBase + 1] + subCost + firstSubPen
                if (sub2 < b2) b2 = sub2
                val ins2 = cur[prevBase + 1] + insCost
                if (ins2 < b2) b2 = ins2

                if (canTrans && i >= 2) {
                    val im2 = i - 2
                    val m2 = input[im2] == c
                    val m1 = input[im1] == pc
                    val te = 1 + (if (m2) 0 else 1) + (if (m1) 0 else 1)
                    if (te <= 2) {
                        val c2 = if (cKey in 0 until SpatialModel.KEYS) chCosts[im2 * SpatialModel.KEYS + cKey]
                        else if (m2) 0f else chFloor
                        val c1 = if (pcKey in 0 until SpatialModel.KEYS) chCosts[im1 * SpatialModel.KEYS + pcKey]
                        else if (m1) 0f else chFloor
                        val tc = transBasePen + c2 + c1
                        val p2Base = base - 6
                        if (te == 1) {
                            val t1 = p2[p2Base] + tc
                            if (t1 < b1) b1 = t1
                            val t2 = p2[p2Base + 1] + tc
                            if (t2 < b2) b2 = t2
                        } else {
                            val t2 = p2[p2Base] + tc
                            if (t2 < b2) b2 = t2
                        }
                    }
                }
                cur[base] = b0
                cur[base + 1] = b1
                cur[base + 2] = b2
                val sMin = suffixMin[i]
                if ((if (b0 < b1) b0 else b1) + sMin <= maxC) hasEditBudget = true
                if ((!sameLengthAtMaxEdit || i == d) && b2 + suffixLiteral[i] <= maxC2) hasZeroEdit = true
            }
            rowHasK0[d] = hasK0
            if (hasEditBudget) return ROW_CONTINUE
            if (canTransChild(cKey)) return ROW_CONTINUE
            return if (hasZeroEdit) ROW_EXACT_ONLY else ROW_PRUNE
        }

        /**
         * Fast path for `e == 2` when neither `p1` nor `p2` has any surviving `k == 0` cell (~85% of visited nodes):
         * `b0` is always `INF`, `b1` only survives via an exact match `input[i-1] == c`, and transpositions can only
         * reach `k == 2` via `te == 1` from `p2[i-2, 1]`.
         */
        private fun computeRowE2FromK1(d: Int, c: Char): Int {
            out.nodesVisited++
            rowHasK0[d] = false
            val cur = rows[d]
            val p1 = rows[d - 1]
            val p2 = if (d >= 2) rows[d - 2] else null
            path[d - 1] = c
            val pc = if (d >= 2) path[d - 2] else '\u0000'
            val cKey = c - 'a'
            val pcKey = pc - 'a'
            val omit = (if (d >= 2 && c == pc) repeatOmission else omission) + (if (d == 1) firstOmitPenalty else 0f)
            val iLo = maxOf(0, d - 2)
            val iHi = minOf(n, d + 2)
            val cInInput = if (cKey in 0 until SpatialModel.KEYS) {
                (inputCharMask and (1 shl cKey)) != 0
            } else {
                (inputCharMask and NON_ASCII_TRANS_BIT) != 0
            }
            val transChild = if (cKey in 0 until SpatialModel.KEYS) {
                (curTransMask and (1 shl cKey)) != 0
            } else {
                (curTransMask and NON_ASCII_TRANS_BIT) != 0
            }
            // Ultra-fast branch when `c` does not appear anywhere in `input` (~75% of calls):
            // `b0` and `b1` are guaranteed INF, no repeat-insertion and no transposition can occur.
            if (!cInInput) {
                var hasZeroEdit = false
                val maxC2 = maxCostMaxEdit
                var startI = iLo
                if (iLo == 0) {
                    val b2 = p1[1] + omit
                    cur[0] = INF
                    cur[1] = INF
                    cur[2] = b2
                    if (!sameLengthAtMaxEdit && b2 + suffixLiteral[0] <= maxC2) hasZeroEdit = true
                    startI = 1
                } else {
                    val g = (iLo - 1) * 3
                    cur[g] = INF; cur[g + 1] = INF; cur[g + 2] = INF
                }
                val isAsciiKey = cKey in 0 until SpatialModel.KEYS
                for (i in startI..iHi) {
                    val im1 = i - 1
                    val subCost = if (isAsciiKey) chCosts[im1 * SpatialModel.KEYS + cKey] else chFloor
                    val base = i * 3
                    val prevBase = base - 3
                    var b2 = p1[base + 1] + omit
                    val sub2 = p1[prevBase + 1] + subCost
                    if (sub2 < b2) b2 = sub2
                    cur[base] = INF
                    cur[base + 1] = INF
                    cur[base + 2] = b2
                    if ((!sameLengthAtMaxEdit || i == d) && b2 + suffixLiteral[i] <= maxC2) hasZeroEdit = true
                }
                if (iHi < n) {
                    val g = (iHi + 1) * 3
                    cur[g] = INF; cur[g + 1] = INF; cur[g + 2] = INF
                }
                if (transChild) return ROW_CONTINUE
                return if (hasZeroEdit) ROW_EXACT_ONLY else ROW_PRUNE
            }
            if (iLo > 0) {
                val g = (iLo - 1) * 3
                cur[g] = INF; cur[g + 1] = INF; cur[g + 2] = INF
            }
            if (iHi < n) {
                val g = (iHi + 1) * 3
                cur[g] = INF; cur[g + 1] = INF; cur[g + 2] = INF
            }
            var hasEditBudget = false
            var hasZeroEdit = false
            val maxC = budget
            val maxC2 = maxCostMaxEdit
            var startI = iLo
            if (iLo == 0) {
                val b2 = p1[1] + omit
                cur[0] = INF
                cur[1] = INF
                cur[2] = b2
                if (!sameLengthAtMaxEdit && b2 + suffixLiteral[0] <= maxC2) hasZeroEdit = true
                startI = 1
            }
            val transBasePen = transposition + (if (d == 2) firstPenalty else 0f)
            val canTrans = p2 != null && c != pc
            for (i in startI..iHi) {
                val im1 = i - 1
                val subCost = if (cKey in 0 until SpatialModel.KEYS) chCosts[im1 * SpatialModel.KEYS + cKey]
                else if (input[im1] == c) 0f else chFloor
                val match = input[im1] == c
                val insCost = (if (i >= 2 && input[i - 2] == c) minOf(insertion, repeatInsertion + subCost) else insertion) +
                    (if (i == 1) firstInsertPenalty else 0f)
                val base = i * 3
                val prevBase = base - 3
                val b1 = if (match) p1[prevBase + 1] + subCost else INF
                var b2 = p1[base + 1] + omit
                val sub2 = if (match) p1[prevBase + 2] + subCost else p1[prevBase + 1] + subCost
                if (sub2 < b2) b2 = sub2
                val ins2 = cur[prevBase + 1] + insCost
                if (ins2 < b2) b2 = ins2
                if (canTrans && i >= 2 && input[i - 2] == c && input[im1] == pc) {
                    val c2 = if (cKey in 0 until SpatialModel.KEYS) chCosts[(i - 2) * SpatialModel.KEYS + cKey] else 0f
                    val c1 = if (pcKey in 0 until SpatialModel.KEYS) chCosts[im1 * SpatialModel.KEYS + pcKey] else 0f
                    val t2 = p2[base - 5] + transBasePen + c2 + c1
                    if (t2 < b2) b2 = t2
                }
                cur[base] = INF
                cur[base + 1] = b1
                cur[base + 2] = b2
                if (b1 + suffixMin[i] <= maxC) hasEditBudget = true
                if ((!sameLengthAtMaxEdit || i == d) && b2 + suffixLiteral[i] <= maxC2) hasZeroEdit = true
            }
            if (hasEditBudget) return ROW_CONTINUE
            if (transChild) return ROW_CONTINUE
            return if (hasZeroEdit) ROW_EXACT_ONLY else ROW_PRUNE
        }

        /** Specialized unrolled DP row for `e == 1` (`w == 2`). */
        private fun computeRowE1(d: Int, c: Char): Int {
            out.nodesVisited++
            val cur = rows[d]
            val p1 = rows[d - 1]
            val p2 = if (d >= 2) rows[d - 2] else null
            path[d - 1] = c
            val pc = if (d >= 2) path[d - 2] else '\u0000'
            val cKey = c - 'a'
            val pcKey = pc - 'a'
            val omit = (if (d >= 2 && c == pc) repeatOmission else omission) + (if (d == 1) firstOmitPenalty else 0f)
            val iLo = maxOf(0, d - 1)
            val iHi = minOf(n, d + 1)
            if (iLo > 0) {
                val g = (iLo - 1) * 2
                cur[g] = INF; cur[g + 1] = INF
            }
            if (iHi < n) {
                val g = (iHi + 1) * 2
                cur[g] = INF; cur[g + 1] = INF
            }
            var hasEditBudget = false
            var hasZeroEdit = false
            val maxC = budget
            val maxC1 = maxCostMaxEdit
            var startI = iLo
            if (iLo == 0) {
                val b1 = p1[0] + omit
                cur[0] = INF
                cur[1] = b1
                if (b1 + suffixLiteral[0] <= maxC1) hasZeroEdit = true
                startI = 1
            }
            val transBasePen = transposition + (if (d == 2) firstPenalty else 0f)
            val canTrans = p2 != null && c != pc
            for (i in startI..iHi) {
                val im1 = i - 1
                val subCost = if (cKey in 0 until SpatialModel.KEYS) chCosts[im1 * SpatialModel.KEYS + cKey]
                else if (input[im1] == c) 0f else chFloor
                val match = input[im1] == c
                val insCost = (if (i >= 2 && input[i - 2] == c) minOf(insertion, repeatInsertion + subCost) else insertion) +
                    (if (i == 1) firstInsertPenalty else 0f)
                val firstSubPen = if (d == 1 && i == 1 && !match && (!usesTouches || (touchFirstThreshold > 0f && subCost > lit0Cost + touchFirstThreshold))) {
                    firstPenalty
                } else {
                    0f
                }
                val base = i * 2
                val prevBase = base - 2
                val b0 = if (match) p1[prevBase] + subCost else INF
                var b1 = p1[base] + omit
                val sub1 = if (match) p1[prevBase + 1] + subCost
                else p1[prevBase] + subCost + firstSubPen
                if (sub1 < b1) b1 = sub1
                val ins1 = cur[prevBase] + insCost
                if (ins1 < b1) b1 = ins1
                if (canTrans && i >= 2) {
                    val im2 = i - 2
                    if (input[im2] == c && input[im1] == pc) {
                        val c2 = if (cKey in 0 until SpatialModel.KEYS) chCosts[im2 * SpatialModel.KEYS + cKey] else 0f
                        val c1 = if (pcKey in 0 until SpatialModel.KEYS) chCosts[im1 * SpatialModel.KEYS + pcKey] else 0f
                        val t1 = p2[base - 4] + transBasePen + c2 + c1
                        if (t1 < b1) b1 = t1
                    }
                }
                cur[base] = b0
                cur[base + 1] = b1
                if (b0 + suffixMin[i] <= maxC) hasEditBudget = true
                if (b1 + suffixLiteral[i] <= maxC1) hasZeroEdit = true
            }
            if (hasEditBudget) return ROW_CONTINUE
            if (canTransChild(cKey)) return ROW_CONTINUE
            return if (hasZeroEdit) ROW_EXACT_ONLY else ROW_PRUNE
        }

        private fun computeRowGeneric(d: Int, c: Char): Int {
            out.nodesVisited++
            val cur = rows[d]
            val p1 = rows[d - 1]
            val p2 = if (d >= 2) rows[d - 2] else null
            path[d - 1] = c
            val pc = if (d >= 2) path[d - 2] else '\u0000'
            val cKey = c - 'a'
            val pcKey = pc - 'a'
            val omit = (if (d >= 2 && c == pc) repeatOmission else omission) + (if (d == 1) firstOmitPenalty else 0f)
            val iLo = maxOf(0, d - e)
            val iHi = minOf(n, d + e)
            if (iLo > 0) {
                val g = (iLo - 1) * w
                for (k in 0 until w) cur[g + k] = INF
            }
            if (iHi < n) {
                val g = (iHi + 1) * w
                for (k in 0 until w) cur[g + k] = INF
            }
            var hasEditBudget = false
            var hasZeroEdit = false
            for (i in iLo..iHi) {
                val subCost: Float
                val subEdit: Int
                val insCost: Float
                if (i >= 1) {
                    subCost = charCost(i - 1, c, cKey)
                    subEdit = if (input[i - 1] == c) 0 else 1
                    insCost = (if (i >= 2 && input[i - 2] == c) minOf(insertion, repeatInsertion + subCost) else insertion) +
                        (if (i == 1) firstInsertPenalty else 0f)
                } else {
                    subCost = INF
                    subEdit = 0
                    insCost = INF
                }
                var transCost = INF
                var transEdit = 0
                if (p2 != null && i >= 2 && c != pc) {
                    transCost = transposition + charCost(i - 2, c, cKey) + charCost(i - 1, pc, pcKey) +
                        (if (d == 2) firstPenalty else 0f)
                    transEdit = 1 + (if (input[i - 2] != c) 1 else 0) + (if (input[i - 1] != pc) 1 else 0)
                }
                val subPenalty = if (d == 1 && i == 1 && subEdit == 1 && (!usesTouches || (touchFirstThreshold > 0f && subCost > lit0Cost + touchFirstThreshold))) {
                    firstPenalty
                } else {
                    0f
                }
                val base = i * w
                val sMin = suffixMin[i]
                for (k in 0..e) {
                    var best = INF
                    if (k >= 1) {
                        val v = p1[base + k - 1] + omit
                        if (v < best) best = v
                    }
                    if (i >= 1) {
                        if (k >= subEdit) {
                            val v = p1[base - w + k - subEdit] + subCost + subPenalty
                            if (v < best) best = v
                        }
                        if (k >= 1) {
                            val v = cur[base - w + k - 1] + insCost
                            if (v < best) best = v
                        }
                    }
                    if (k >= transEdit && transCost < INF) {
                        val v = p2!![base - 2 * w + k - transEdit] + transCost
                        if (v < best) best = v
                    }
                    cur[base + k] = best
                    if (k < e) {
                        if (best + sMin <= budget) hasEditBudget = true
                    } else {
                        if (best + suffixLiteral[i] <= maxCostMaxEdit) hasZeroEdit = true
                    }
                }
            }
            if (hasEditBudget) return ROW_CONTINUE
            if (canTransChild(cKey)) return ROW_CONTINUE
            return if (hasZeroEdit) ROW_EXACT_ONLY else ROW_PRUNE
        }

    }

    companion object {
        private const val INF = 1e9f
        private const val ROW_PRUNE = 0
        private const val ROW_CONTINUE = 1
        private const val ROW_EXACT_ONLY = 2
        private const val NON_ASCII_TRANS_BIT = 1 shl 26
    }
}
