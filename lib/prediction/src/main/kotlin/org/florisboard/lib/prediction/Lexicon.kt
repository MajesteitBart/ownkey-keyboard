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
 * The words of one [WordLanguageModel] grouped by key form ([TextFolding.keyForm]) and sorted lexicographically.
 *
 * A *position* `0 until size` addresses one distinct key form; its *group* lists the model ids that share it,
 * best unigram first (`"een"` -> `[een, één, eén]`, `"dont"` -> `[don't, dont]`). The sorted key forms act as a
 * virtual trie: the words below a prefix form a contiguous position range, and children are found by binary
 * search, so no node objects exist. A blocked sparse table over the best unigram per position answers top-k
 * queries for any range in `O(k (log k + B))`.
 *
 * Everything is stored in primitive arrays, about 30 bytes per word ([heapBytes]; 7.6 MB for 250k Dutch words): the
 * key-form characters one byte each ([KeyChars]), five int or float tables and the range-maximum table. No word
 * strings are kept; [keyForm] builds one on demand. [build] sorts the whole vocabulary: for 150k words it took about 70 ms warm and 80-160 ms
 * cold on a desktop JVM. That has not been measured on ART, where it is likely several times slower, so never call
 * [build] (or construct a [PredictionEngine]) on the main thread. Instances are immutable and thread-safe.
 */
class Lexicon private constructor(
    /** The model whose ids the groups contain. */
    val model: WordLanguageModel,
    private val chars: KeyChars,
    private val keyStart: IntArray,
    private val groupStart: IntArray,
    private val groupIds: IntArray,
    private val best: FloatArray,
    private val posOfId: IntArray,
) {
    /** Number of distinct key forms. */
    val size: Int get() = best.size

    /** Number of model ids in all groups. */
    val wordCount: Int get() = groupIds.size

    private val rmq = RangeArgMax(best)
    private val topKScratch = ThreadLocal.withInitial { TopKScratch() }

    /** Precomputed depth-0 trie children (char, [lo, hi)), eliminating binary search at the root. */
    internal val rootChar: CharArray
    internal val rootLo: IntArray
    internal val rootHi: IntArray
    /** Precomputed depth-1 trie children indexed by root child `r`: edges `d1Start[r] until d1Start[r + 1]`. */
    internal val d1Start: IntArray
    internal val d1Char: CharArray
    internal val d1Lo: IntArray
    internal val d1Hi: IntArray
    /** Precomputed depth-2 trie children indexed by depth-1 edge `e1`: edges `d2Start[e1] until d2Start[e1 + 1]`. */
    internal val d2Start: IntArray
    internal val d2Char: CharArray
    internal val d2Lo: IntArray
    internal val d2Hi: IntArray

    init {
        val rc = ArrayList<Char>(32)
        val rl = ArrayList<Int>(32)
        val rh = ArrayList<Int>(32)
        var start = 0
        while (start < size) {
            if (keyLength(start) == 0) {
                start++
                continue
            }
            val c = charAt(start, 0)
            val end = upperBoundChar(start, size, 0, c)
            rc.add(c); rl.add(start); rh.add(end)
            start = end
        }
        val rn = rc.size
        rootChar = CharArray(rn) { rc[it] }
        rootLo = IntArray(rn) { rl[it] }
        rootHi = IntArray(rn) { rh[it] }

        d1Start = IntArray(rn + 1)
        val dc = ArrayList<Char>(rn * 20)
        val dl = ArrayList<Int>(rn * 20)
        val dh = ArrayList<Int>(rn * 20)
        for (r in 0 until rn) {
            d1Start[r] = dc.size
            val lo = rootLo[r]
            val hi = rootHi[r]
            var s = if (keyLength(lo) == 1) lo + 1 else lo
            while (s < hi) {
                val c = charAt(s, 1)
                val end = upperBoundChar(s, hi, 1, c)
                dc.add(c); dl.add(s); dh.add(end)
                s = end
            }
        }
        d1Start[rn] = dc.size
        val d1n = dc.size
        d1Char = CharArray(d1n) { dc[it] }
        d1Lo = IntArray(d1n) { dl[it] }
        d1Hi = IntArray(d1n) { dh[it] }

        d2Start = IntArray(d1n + 1)
        val d2c = ArrayList<Char>(d1n * 10)
        val d2l = ArrayList<Int>(d1n * 10)
        val d2h = ArrayList<Int>(d1n * 10)
        for (e1 in 0 until d1n) {
            d2Start[e1] = d2c.size
            val lo = d1Lo[e1]
            val hi = d1Hi[e1]
            var s = if (keyLength(lo) == 2) lo + 1 else lo
            while (s < hi) {
                val c = charAt(s, 2)
                val end = upperBoundChar(s, hi, 2, c)
                d2c.add(c); d2l.add(s); d2h.add(end)
                s = end
            }
        }
        d2Start[d1n] = d2c.size
        d2Char = CharArray(d2c.size) { d2c[it] }
        d2Lo = IntArray(d2l.size) { d2l[it] }
        d2Hi = IntArray(d2h.size) { d2h[it] }
    }

    /**
     * Approximate Java heap bytes of this lexicon's arrays (excluding object headers and the model): the key-form
     * characters, the position, group and id tables and the range-maximum table. No [String] is kept.
     */
    val heapBytes: Long
        get() = chars.heapBytes + 4L * (keyStart.size + groupStart.size + groupIds.size + best.size + posOfId.size +
            rootLo.size + rootHi.size + d1Start.size + d1Lo.size + d1Hi.size +
            d2Start.size + d2Lo.size + d2Hi.size) +
            2L * (rootChar.size + d1Char.size + d2Char.size) + rmq.heapBytes

    fun keyLength(pos: Int): Int = keyStart[pos + 1] - keyStart[pos]

    fun keyForm(pos: Int): String = chars.string(keyStart[pos], keyLength(pos))

    /** Character [depth] of the key form at [pos]; [depth] must be below [keyLength]. */
    fun charAt(pos: Int, depth: Int): Char = chars[keyStart[pos] + depth]

    fun groupSize(pos: Int): Int = groupStart[pos + 1] - groupStart[pos]

    /** Model id number [index] of the group at [pos]; index 0 has the best unigram. */
    fun groupId(pos: Int, index: Int): Int = groupIds[groupStart[pos] + index]

    /** Best unigram log probability within the group at [pos]. */
    fun bestUnigram(pos: Int): Double = best[pos].toDouble()

    /** Sorted position of model id [id], or -1 if the word has an empty key form or is the sentence token. */
    fun positionOf(id: Int): Int = if (id >= 0 && id < posOfId.size) posOfId[id] else -1

    /** Position of [keyForm], or -1. */
    fun find(keyForm: CharSequence): Int {
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val c = compareKey(mid, keyForm)
            when {
                c < 0 -> lo = mid + 1
                c > 0 -> hi = mid
                else -> return mid
            }
        }
        return -1
    }

    /** Positions whose key form starts with [prefix], as `lo until hi` (empty when there are none). */
    fun prefixRange(prefix: CharSequence): IntRange {
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (comparePrefix(mid, prefix) < 0) lo = mid + 1 else hi = mid
        }
        val start = lo
        hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (comparePrefix(mid, prefix) <= 0) lo = mid + 1 else hi = mid
        }
        return start until lo
    }

    /**
     * First position in `[lo, hi)` whose character at [depth] is greater than [c]. All key forms in the range must
     * be longer than [depth] and share their first [depth] characters.
     */
    fun upperBoundChar(lo: Int, hi: Int, depth: Int, c: Char): Int {
        val span = hi - lo
        val ks = keyStart
        val ch = chars
        val cb = ch.bytes
        val target = c.code
        if (target in 1..0xFF) {
            if (span <= 8) {
                var i = lo
                while (i < hi) {
                    val b = cb[ks[i] + depth].toInt() and 0xFF
                    if (b == 0 || b > target) break
                    i++
                }
                return i
            }
            var l = lo + 1
            var step = 1
            while (l < hi) {
                val b = cb[ks[l] + depth].toInt() and 0xFF
                if (b == 0 || b > target) break
                l += step
                step = step shl 1
            }
            var h = minOf(l, hi)
            l = lo + (step ushr 1)
            while (l < h) {
                val mid = (l + h) ushr 1
                val b = cb[ks[mid] + depth].toInt() and 0xFF
                if (b != 0 && b <= target) l = mid + 1 else h = mid
            }
            return l
        }
        if (span <= 8) {
            var i = lo
            while (i < hi && ch[ks[i] + depth] <= c) i++
            return i
        }
        var l = lo + 1
        var step = 1
        while (l < hi && ch[ks[l] + depth] <= c) {
            l += step
            step = step shl 1
        }
        var h = minOf(l, hi)
        l = lo + (step ushr 1)
        while (l < h) {
            val mid = (l + h) ushr 1
            if (ch[ks[mid] + depth] <= c) l = mid + 1 else h = mid
        }
        return l
    }

    /**
     * Compares key at [pos] starting at [depth] against `input[from until to]`.
     * When [prefixOnly] is true, returns 0 if key starts with `input[from until to]` at [depth].
     */
    private fun compareSuffix(pos: Int, depth: Int, input: String, from: Int, to: Int, prefixOnly: Boolean): Int {
        val start = keyStart[pos]
        val remKey = keyStart[pos + 1] - start - depth
        val remIn = to - from
        val n = minOf(remKey, remIn)
        val base = start + depth
        val ch = chars
        val cb = ch.bytes
        for (t in 0 until n) {
            val raw = cb[base + t].toInt() and 0xFF
            val a = if (raw != 0) raw else ch[base + t].code
            val b = input[from + t].code
            if (a != b) return a - b
        }
        return if (prefixOnly) {
            if (remKey >= remIn) 0 else -1
        } else {
            remKey - remIn
        }
    }

    /**
     * Narrows `[lo, hi)` (where all keys share their first [depth] characters) to the subrange whose characters at
     * `depth until depth + (to - from)` equal `input[from until to]`.
     * Uses a single binary search for the lower bound; returns 0L immediately on miss (~98% of calls).
     * When [needUpperBound] is false (full-word-only search), returns `(sLo shl 32) or (sLo + 1)` iff `sLo` is an
     * exact full word of length `depth + (to - from)`, avoiding any second search.
     */
    fun matchSuffixPacked(
        lo: Int,
        hi: Int,
        depth: Int,
        input: String,
        from: Int,
        to: Int,
        needUpperBound: Boolean = true,
    ): Long {
        var l = lo
        val h = hi
        if (l < h && keyStart[l + 1] - keyStart[l] == depth) l++
        if (l >= h) return 0L
        val rem = to - from
        if (h - l == 1) {
            val base = keyStart[l]
            val kl = keyStart[l + 1] - base
            if (needUpperBound) {
                if (kl < depth + rem) return 0L
            } else {
                if (kl != depth + rem) return 0L
            }
            val ch = chars
            for (t in 0 until rem) {
                if (ch[base + depth + t] != input[from + t]) return 0L
            }
            return (l.toLong() shl 32) or (h.toLong() and 0xFFFFFFFFL)
        }
        // Quick O(1) first-char range rejection before binary search.
        val c0 = input[from]
        val ch = chars
        val cb = ch.bytes
        val ks = keyStart
        val asciiC0 = c0.code in 1..127
        val c0Code = c0.code
        if (asciiC0) {
            val firstB = cb[ks[l] + depth].toInt() and 0xFF
            val lastB = cb[ks[h - 1] + depth].toInt() and 0xFF
            if (firstB != 0 && c0Code < firstB) return 0L
            if (lastB != 0 && c0Code > lastB) return 0L
        } else {
            if (c0 < ch[ks[l] + depth] || c0 > ch[ks[h - 1] + depth]) return 0L
        }
        // Small range linear scan avoids binary search branch mispredictions.
        var bLo: Int
        if (h - l <= 6) {
            bLo = l
            while (bLo < h) {
                if (asciiC0) {
                    val b = cb[ks[bLo] + depth].toInt() and 0xFF
                    if (b != 0) {
                        if (b < c0Code) { bLo++; continue }
                        if (b > c0Code) return 0L
                    }
                }
                val cmp = compareSuffix(bLo, depth, input, from, to, prefixOnly = false)
                if (cmp >= 0) break
                bLo++
            }
        } else {
            // Single binary search for lower bound of input[from until to] at depth, with inline first-byte check.
            bLo = l
            var bHi = h
            if (asciiC0) {
                while (bLo < bHi) {
                    val mid = (bLo + bHi) ushr 1
                    val b = cb[ks[mid] + depth].toInt() and 0xFF
                    if (b != 0 && b != c0Code) {
                        if (b < c0Code) bLo = mid + 1 else bHi = mid
                    } else if (compareSuffix(mid, depth, input, from, to, prefixOnly = false) < 0) {
                        bLo = mid + 1
                    } else {
                        bHi = mid
                    }
                }
            } else {
                while (bLo < bHi) {
                    val mid = (bLo + bHi) ushr 1
                    if (compareSuffix(mid, depth, input, from, to, prefixOnly = false) < 0) bLo = mid + 1 else bHi = mid
                }
            }
        }
        if (bLo >= h) return 0L
        // Verify bLo actually starts with input[from until to] at depth.
        val base = ks[bLo]
        val kl = ks[bLo + 1] - base
        if (needUpperBound) {
            if (kl < depth + rem) return 0L
        } else {
            if (kl != depth + rem) return 0L
        }
        val dBase = base + depth
        for (t in 0 until rem) {
            val raw = cb[dBase + t].toInt() and 0xFF
            val kch = if (raw != 0) raw.toChar() else ch[dBase + t]
            if (kch != input[from + t]) return 0L
        }
        if (!needUpperBound) {
            return (bLo.toLong() shl 32) or ((bLo + 1).toLong() and 0xFFFFFFFFL)
        }
        // Find upper bound using galloping search from bLo (matching ranges are usually tiny).
        var uLo = bLo + 1
        var step = 1
        while (uLo < h && compareSuffix(uLo, depth, input, from, to, prefixOnly = true) == 0) {
            uLo += step
            step = step shl 1
        }
        var uHi = minOf(uLo, h)
        uLo = bLo + (step ushr 1)
        while (uLo < uHi) {
            val mid = (uLo + uHi) ushr 1
            if (compareSuffix(mid, depth, input, from, to, prefixOnly = true) <= 0) uLo = mid + 1 else uHi = mid
        }
        return (bLo.toLong() shl 32) or (uLo.toLong() and 0xFFFFFFFFL)
    }

    private class TopKScratch {
        var hLo = IntArray(64)
        var hHi = IntArray(64)
        var hArg = IntArray(64)

        fun ensure(cap: Int) {
            if (hLo.size < cap) {
                hLo = IntArray(cap)
                hHi = IntArray(cap)
                hArg = IntArray(cap)
            }
        }
    }

    /**
     * Writes up to [k] positions of `[lo, hi)` with the best unigram into [out], best first (ties by position),
     * and returns how many were written.
     */
    fun topByUnigram(lo: Int, hi: Int, k: Int, out: IntArray): Int {
        if (lo >= hi || k <= 0) return 0
        val limit = minOf(k, out.size, hi - lo)
        val cap = 2 * limit + 2
        val scratch = topKScratch.get()
        scratch.ensure(cap)
        val hLo = scratch.hLo
        val hHi = scratch.hHi
        val hArg = scratch.hArg
        val bestArr = best
        val r = rmq
        var heapSize = 0

        // Push initial [lo, hi)
        hLo[0] = lo; hHi[0] = hi; hArg[0] = r.argMax(lo, hi)
        heapSize = 1

        var count = 0
        while (count < limit && heapSize > 0) {
            val l = hLo[0]
            val h = hHi[0]
            val m = hArg[0]
            heapSize--
            if (heapSize > 0) {
                val lastLo = hLo[heapSize]
                val lastHi = hHi[heapSize]
                val lastArg = hArg[heapSize]
                val lastVal = bestArr[lastArg]
                var i = 0
                while (true) {
                    val left = (i shl 1) + 1
                    if (left >= heapSize) break
                    val right = left + 1
                    var child = left
                    var childArg = hArg[left]
                    var childVal = bestArr[childArg]
                    if (right < heapSize) {
                        val rArg = hArg[right]
                        val rVal = bestArr[rArg]
                        if (rVal > childVal || (rVal == childVal && rArg < childArg)) {
                            child = right; childArg = rArg; childVal = rVal
                        }
                    }
                    if (!(childVal > lastVal || (childVal == lastVal && childArg < lastArg))) break
                    hLo[i] = hLo[child]; hHi[i] = hHi[child]; hArg[i] = childArg
                    i = child
                }
                hLo[i] = lastLo; hHi[i] = lastHi; hArg[i] = lastArg
            }
            out[count++] = m
            if (count >= limit) break
            if (l < m) {
                val arg = r.argMax(l, m)
                val argVal = bestArr[arg]
                var i = heapSize++
                while (i > 0) {
                    val parent = (i - 1) shr 1
                    val pArg = hArg[parent]
                    val pVal = bestArr[pArg]
                    if (!(argVal > pVal || (argVal == pVal && arg < pArg))) break
                    hLo[i] = hLo[parent]; hHi[i] = hHi[parent]; hArg[i] = pArg
                    i = parent
                }
                hLo[i] = l; hHi[i] = m; hArg[i] = arg
            }
            if (m + 1 < h) {
                val arg = r.argMax(m + 1, h)
                val argVal = bestArr[arg]
                var i = heapSize++
                while (i > 0) {
                    val parent = (i - 1) shr 1
                    val pArg = hArg[parent]
                    val pVal = bestArr[pArg]
                    if (!(argVal > pVal || (argVal == pVal && arg < pArg))) break
                    hLo[i] = hLo[parent]; hHi[i] = hHi[parent]; hArg[i] = pArg
                    i = parent
                }
                hLo[i] = m + 1; hHi[i] = h; hArg[i] = arg
            }
        }
        return count
    }

    private fun compareKey(pos: Int, key: CharSequence): Int {
        val start = keyStart[pos]
        val len = keyStart[pos + 1] - start
        val n = minOf(len, key.length)
        for (i in 0 until n) {
            val a = chars[start + i]
            val b = key[i]
            if (a != b) return a.compareTo(b)
        }
        return len - key.length
    }

    /** Negative if the key at [pos] sorts before every key starting with [prefix], 0 if it starts with it. */
    private fun comparePrefix(pos: Int, prefix: CharSequence): Int {
        val start = keyStart[pos]
        val len = keyStart[pos + 1] - start
        val n = minOf(len, prefix.length)
        for (i in 0 until n) {
            val a = chars[start + i]
            val b = prefix[i]
            if (a != b) return a.compareTo(b)
        }
        return if (len >= prefix.length) 0 else -1
    }

    companion object {
        /** Groups and sorts all words of [model]; see the class documentation. */
        fun build(model: WordLanguageModel): Lexicon {
            val v = model.vocabularySize
            val kfs = arrayOfNulls<String>(v)
            val uni = FloatArray(v)
            val ids = IntArray(v)
            var m = 0
            for (id in 0 until v) {
                if (id == model.bosId) continue
                val kf = TextFolding.keyForm(model.word(id))
                if (kf.isEmpty()) continue
                kfs[id] = kf
                uni[id] = model.unigramLogProb(id).toFloat()
                ids[m++] = id
            }
            val order = ids.copyOf(m)
            fun cmpFull(a: Int, b: Int): Int {
                val c = kfs[a]!!.compareTo(kfs[b]!!)
                if (c != 0) return c
                val ua = uni[a]
                val ub = uni[b]
                return when {
                    ua > ub -> -1
                    ua < ub -> 1
                    else -> a - b
                }
            }
            var keySorted = true
            for (i in 1 until m) {
                if (kfs[order[i - 1]]!! > kfs[order[i]]!!) {
                    keySorted = false
                    break
                }
            }
            if (keySorted) {
                // Already in key order (for example a vocabulary sorted by folded form): only order each group.
                var i = 0
                while (i < m) {
                    var j = i + 1
                    val key = kfs[order[i]]!!
                    while (j < m && kfs[order[j]] == key) j++
                    if (j - i > 1) {
                        for (p in i + 1 until j) {
                            val v = order[p]
                            var q = p - 1
                            while (q >= i && (uni[order[q]] < uni[v] || (uni[order[q]] == uni[v] && order[q] > v))) {
                                order[q + 1] = order[q]
                                q--
                            }
                            order[q + 1] = v
                        }
                    }
                    i = j
                }
            } else {
                // Primitive natural-run merge sort: zero Integer boxing and O(N) on nearly-sorted NgramModel vocabs.
                val aux = IntArray(m)
                val runStarts = IntArray(minOf(m, 4096) + 2)
                var runs = 0
                var i = 0
                while (i < m) {
                    if (runs + 2 >= runStarts.size) break
                    runStarts[runs++] = i
                    var j = i + 1
                    while (j < m && cmpFull(order[j - 1], order[j]) <= 0) j++
                    // Extend tiny runs with insertion sort up to 32 elements.
                    val minEnd = minOf(m, i + 32)
                    while (j < minEnd) {
                        val v = order[j]
                        var q = j - 1
                        while (q >= i && cmpFull(order[q], v) > 0) {
                            order[q + 1] = order[q]
                            q--
                        }
                        order[q + 1] = v
                        j++
                    }
                    i = j
                }
                if (i < m) {
                    // Fallback if there were >4096 unsorted runs: top-down primitive mergesort on [0, m).
                    fun sortRange(lo: Int, hi: Int) {
                        if (hi - lo <= 32) {
                            for (p in lo + 1 until hi) {
                                val v = order[p]
                                var q = p - 1
                                while (q >= lo && cmpFull(order[q], v) > 0) {
                                    order[q + 1] = order[q]
                                    q--
                                }
                                order[q + 1] = v
                            }
                            return
                        }
                        val mid = (lo + hi) ushr 1
                        sortRange(lo, mid)
                        sortRange(mid, hi)
                        if (cmpFull(order[mid - 1], order[mid]) <= 0) return
                        System.arraycopy(order, lo, aux, lo, hi - lo)
                        var a = lo; var b = mid; var k = lo
                        while (a < mid && b < hi) {
                            order[k++] = if (cmpFull(aux[a], aux[b]) <= 0) aux[a++] else aux[b++]
                        }
                        while (a < mid) order[k++] = aux[a++]
                        while (b < hi) order[k++] = aux[b++]
                    }
                    sortRange(0, m)
                } else {
                    runStarts[runs] = m
                    var curRuns = runs
                    while (curRuns > 1) {
                        var nextRuns = 0
                        var r = 0
                        while (r < curRuns) {
                            val lo = runStarts[r]
                            if (r + 1 == curRuns) {
                                runStarts[nextRuns++] = lo
                                r++
                                continue
                            }
                            val mid = runStarts[r + 1]
                            val hi = runStarts[r + 2]
                            if (cmpFull(order[mid - 1], order[mid]) > 0) {
                                System.arraycopy(order, lo, aux, lo, hi - lo)
                                var a = lo; var b = mid; var k = lo
                                while (a < mid && b < hi) {
                                    order[k++] = if (cmpFull(aux[a], aux[b]) <= 0) aux[a++] else aux[b++]
                                }
                                while (a < mid) order[k++] = aux[a++]
                                while (b < hi) order[k++] = aux[b++]
                            }
                            runStarts[nextRuns++] = lo
                            r += 2
                        }
                        runStarts[nextRuns] = m
                        curRuns = nextRuns
                    }
                }
            }

            var n = 0
            var totalChars = 0
            for (i in 0 until m) {
                if (i == 0 || kfs[order[i]] != kfs[order[i - 1]]) {
                    n++
                    totalChars += kfs[order[i]]!!.length
                }
            }
            val chars = KeyChars.Builder(totalChars)
            val keyStart = IntArray(n + 1)
            val groupStart = IntArray(n + 1)
            val best = FloatArray(n)
            val posOfId = IntArray(v) { -1 }
            var p = -1
            var c = 0
            for (i in 0 until m) {
                val id = order[i]
                val kf = kfs[id]!!
                if (i == 0 || kf != kfs[order[i - 1]]) {
                    p++
                    keyStart[p] = c
                    chars.append(kf)
                    c += kf.length
                    groupStart[p] = i
                    best[p] = uni[id]
                }
                posOfId[id] = p
            }
            keyStart[n] = c
            groupStart[n] = m
            return Lexicon(model, chars.build(), keyStart, groupStart, order, best, posOfId)
        }
    }
}

/**
 * The concatenated key forms of a [Lexicon], one byte per character: key forms are lower case and folded, so nearly
 * every character is in U+0001..U+00FF (half the size of a [CharArray]). Any other character is stored as a 0 byte
 * plus an entry in a sorted exception list ("œ", "ł", "ı" and the like; a handful per vocabulary).
 */
internal class KeyChars private constructor(
    internal val bytes: ByteArray,
    private val exceptionIndex: IntArray,
    private val exceptionChars: CharArray,
) {
    val size: Int get() = bytes.size

    val heapBytes: Long get() = bytes.size + 4L * exceptionIndex.size + 2L * exceptionChars.size

    operator fun get(i: Int): Char {
        val b = bytes[i].toInt() and 0xFF
        return if (b != 0) b.toChar() else exceptionChars[exceptionIndex.binarySearch(i)]
    }

    fun string(start: Int, length: Int): String = String(CharArray(length) { get(start + it) })

    class Builder(capacity: Int) {
        private val bytes = ByteArray(capacity)
        private var size = 0
        private var exceptionIndex = IntArray(8)
        private var exceptionChars = CharArray(8)
        private var exceptions = 0

        fun append(s: String) {
            for (ch in s) {
                if (ch.code in 1..0xFF) {
                    bytes[size] = ch.code.toByte()
                } else {
                    if (exceptions == exceptionIndex.size) {
                        exceptionIndex = exceptionIndex.copyOf(2 * exceptions)
                        exceptionChars = exceptionChars.copyOf(2 * exceptions)
                    }
                    exceptionIndex[exceptions] = size
                    exceptionChars[exceptions] = ch
                    exceptions++
                }
                size++
            }
        }

        fun build(): KeyChars {
            check(size == bytes.size) { "expected ${bytes.size} characters, got $size" }
            return KeyChars(bytes, exceptionIndex.copyOf(exceptions), exceptionChars.copyOf(exceptions))
        }
    }
}

/**
 * Range arg-max over a float array: a sparse table over blocks of [BLOCK] values plus linear scans inside the two
 * boundary blocks. Memory is `n / BLOCK * log2(n / BLOCK)` ints instead of `n log n` for a plain sparse table.
 * Ties resolve to the lower index.
 */
internal class RangeArgMax(private val values: FloatArray) {
    private val blocks = (values.size + BLOCK - 1) / BLOCK
    private val table: Array<IntArray>

    init {
        val levels = if (blocks == 0) 0 else 32 - Integer.numberOfLeadingZeros(blocks)
        table = Array(levels) { IntArray(blocks - (1 shl it) + 1) }
        if (levels > 0) {
            val base = table[0]
            for (b in 0 until blocks) base[b] = scan(b * BLOCK, minOf(values.size, (b + 1) * BLOCK))
            for (j in 1 until levels) {
                val prev = table[j - 1]
                val cur = table[j]
                val half = 1 shl (j - 1)
                for (b in cur.indices) cur[b] = pick(prev[b], prev[b + half])
            }
        }
    }

    /** Approximate heap bytes of the block table (the values belong to the caller). */
    val heapBytes: Long get() = table.sumOf { 4L * it.size }

    /** Index of the maximum in `[lo, hi)`, which must be non-empty. */
    fun argMax(lo: Int, hi: Int): Int {
        val bl = lo / BLOCK
        val bh = (hi - 1) / BLOCK
        if (bh - bl <= 1) return scan(lo, hi)
        var best = pick(scan(lo, (bl + 1) * BLOCK), scan(bh * BLOCK, hi))
        val first = bl + 1
        val count = bh - first
        val j = 31 - Integer.numberOfLeadingZeros(count)
        best = pick(best, table[j][first])
        best = pick(best, table[j][bh - (1 shl j)])
        return best
    }

    private fun scan(lo: Int, hi: Int): Int {
        var best = lo
        for (i in lo + 1 until hi) {
            if (values[i] > values[best]) best = i
        }
        return best
    }

    private fun pick(a: Int, b: Int): Int {
        return if (values[b] > values[a] || (values[b] == values[a] && b < a)) b else a
    }

    companion object {
        const val BLOCK = 16
    }
}
