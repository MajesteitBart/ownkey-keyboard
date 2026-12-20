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

package org.florisboard.lib.prediction.neural

import org.florisboard.lib.prediction.WordLanguageModel
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-dependency, memory-mappable INT8 bilingual causal Transformer reranker (`OKNR` v1).
 *
 * See `tools/lm/OKNR_FORMAT.md` for the exact binary layout and forward-pass mathematics. The tied embedding table
 * (`EMBQ`, ~10-11 MB for 55k words x 192 dims) is read directly from the mapped [ByteBuffer] without copying onto the
 * Java heap; the Transformer core (~0.6 MB INT8 on disk, ~2.4 MB pre-dequantized to FP32 `weightsT` for SIMD AXPY)
 * and vocabulary offsets live in heap memory.
 *
 * Thread-safe: all model weights are immutable after [load], scratch vectors live in a [ThreadLocal], and the 4-slot
 * LRU KV cache is shared across threads under a short lock while Transformer forward passes execute lock-free.
 */
class NeuralReranker private constructor(
    private val buf: ByteBuffer,
    val version: Int,
    val vocabSize: Int,
    val dModel: Int,
    val nLayers: Int,
    val nHeads: Int,
    val ffnDim: Int,
    val maxCtx: Int,
    val rmsEps: Float,
    val embScale: Float,
    val metaJson: String,
    val totalBytes: Int,
    private val vocabLenOff: Int,
    private val vocabBlobOff: Int,
    private val vocabOff: IntArray,
    private val embWeightsOff: Int,
    private val embScalesOff: Int,
    private val embBiasOff: Int,
    private val posEmb: FloatArray,
    private val layers: Array<Layer>,
    private val finalNorm: FloatArray,
    private val isHeapCopy: Boolean,
) {
    private val headDim: Int = dModel / nHeads
    private val invSqrtHeadDim: Float = (1.0 / sqrt(headDim.toDouble())).toFloat()
    private val invDModel: Float = 1.0f / dModel.toFloat()

    /** Approximate Java heap bytes retained by this reranker (excluding mapped file pages unless loaded from a stream). */
    val heapBytes: Long = run {
        var bytes = vocabOff.size * 4L + posEmb.size * 4L + finalNorm.size * 4L + metaJson.length * 2L
        for (l in layers) {
            bytes += l.norm1.size * 4L + l.norm2.size * 4L +
                l.wQkv.heapBytes + l.wOut.heapBytes + l.wUp.heapBytes + l.wDown.heapBytes
        }
        if (isHeapCopy) bytes += totalBytes.toLong()
        bytes
    }

    private class QMat(
        val rows: Int,
        val cols: Int,
        /**
         * Pre-dequantized column-major (`cols x rows`) FP32 weights (`weightsT[j * rows + r] = q[r, j] * scale[r]`).
         * Column-major AXPY (`out[r] += wT[off + r] * xj`) has independent per-`r` accumulators, allowing JVM HotSpot
         * C2 (AVX2/AVX-512) and Android ART (arm64 NEON) to auto-vectorize the inner loop with SIMD FMA while preserving
         * exact IEEE-754 accumulation semantics.
         */
        val weightsT: FloatArray,
    ) {
        val heapBytes: Long get() = weightsT.size * 4L

        /** Computes `out = M @ x` via SIMD-vectorizable column-major AXPY. */
        fun matVec(x: FloatArray, out: FloatArray) {
            val rLen = rows
            for (r in 0 until rLen) out[r] = 0f
            matVecAdd(x, out)
        }

        /** Computes `out += M @ x` via SIMD-vectorizable column-major AXPY (unrolled x2 across columns). */
        fun matVecAdd(x: FloatArray, out: FloatArray) {
            val wt = weightsT
            val rLen = rows
            val cLen = cols
            var j = 0
            var off = 0
            val end2 = cLen and 1.inv()
            while (j < end2) {
                val x0 = x[j]
                val x1 = x[j + 1]
                val off1 = off + rLen
                for (r in 0 until rLen) {
                    out[r] += wt[off + r] * x0 + wt[off1 + r] * x1
                }
                off += rLen shl 1
                j += 2
            }
            if (j < cLen) {
                val x0 = x[j]
                for (r in 0 until rLen) {
                    out[r] += wt[off + r] * x0
                }
            }
        }
    }

    private class Layer(
        val norm1: FloatArray,
        val wQkv: QMat,
        val wOut: QMat,
        val norm2: FloatArray,
        val wUp: QMat,
        val wDown: QMat,
    )

    private class CacheSlot(nLayers: Int, maxCtx: Int, dModel: Int) {
        val tokens = IntArray(maxCtx)
        var len: Int = 0
        var stamp: Long = 0L
        val kCache = FloatArray(nLayers * maxCtx * dModel)
        val vCache = FloatArray(nLayers * maxCtx * dModel)
        val h = FloatArray(dModel)
    }

    private inner class ThreadState {
        val x = FloatArray(dModel)
        val u = FloatArray(dModel)
        val qkv = FloatArray(3 * dModel)
        val attOut = FloatArray(dModel)
        val ffn = FloatArray(ffnDim)
        val attScores = FloatArray(maxCtx)
        val strBuf = ByteArray(256)
        val normTokens = IntArray(maxCtx)
        val outH = FloatArray(dModel)
    }

    private val threadStates = ThreadLocal.withInitial { ThreadState() }
    private val cacheLock = Any()
    private val sharedSlots = Array(CACHE_SLOTS) { CacheSlot(nLayers, maxCtx, dModel) }
    private val freeSlots = ArrayDeque<CacheSlot>(MAX_FREE_SLOTS)
    private var sharedClock = 0L
    private val forwardStepsCounter = AtomicLong(0L)

    /** Total Transformer token forward steps executed by this instance (for cache-reuse verification in tests). */
    internal val forwardSteps: Long get() = forwardStepsCounter.get()

    /** Token string at [id] (`0 <= id < vocabSize`). */
    fun token(id: Int): String {
        if (id < 0 || id >= vocabSize) return ""
        val len = buf.get(vocabLenOff + id).toInt() and 0xFF
        val off = vocabBlobOff + vocabOff[id]
        val arr = ByteArray(len)
        for (i in 0 until len) arr[i] = buf.get(off + i)
        return String(arr, StandardCharsets.UTF_8)
    }

    /**
     * Looks up a lowercase normalized token in the sorted vocabulary (`4..vocabSize-1`). Returns [UNK_ID] (0) if absent.
     * Special tokens (`0..3`) are not searched here; use [BOS_NL_ID], [BOS_EN_ID], [BOS_ID].
     */
    fun tokenId(word: String): Int {
        if (word.isEmpty() || vocabSize <= FIRST_WORD_ID) return UNK_ID
        if (word[0] == '<') {
            return when (word) {
                "<bos_nl>" -> BOS_NL_ID
                "<bos_en>" -> BOS_EN_ID
                "<bos>" -> BOS_ID
                else -> UNK_ID
            }
        }
        val utf8 = toUtf8(word, threadStates.get().strBuf)
        val utf8Len = utf8.second
        val target = utf8.first
        var lo = FIRST_WORD_ID
        var hi = vocabSize - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = compareVocabEntry(mid, target, utf8Len)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return UNK_ID
    }

    /**
     * Builds an O(1) mapping array `map[modelWordId] -> neuralTokenId` (unsigned 16-bit in [ShortArray], `0` = `<unk>`)
     * for [model]. Built once when attaching this reranker to a [WordLanguageModel].
     */
    fun bindVocabulary(model: WordLanguageModel): ShortArray {
        val v = model.vocabularySize
        val map = ShortArray(v)
        val bosId = model.bosId
        for (id in 0 until v) {
            if (id == bosId) continue
            val nid = tokenId(model.word(id))
            if (nid != UNK_ID) map[id] = nid.toShort()
        }
        return map
    }

    /**
     * Encodes the context token sequence `tokens[0 until len]` (`1 <= len <= maxCtx`) and returns the final normalized
     * hidden state `h` (length [dModel]). The returned array belongs to the calling thread's scratch state and must be
     * read (never mutated) before the next [encodeContext] call on the same thread.
     */
    fun encodeContext(tokens: IntArray, len: Int): FloatArray {
        require(len in 1..maxCtx) { "context length $len must be in 1..$maxCtx" }
        val st = threadStates.get()
        val normTokens = st.normTokens
        for (i in 0 until len) {
            val tok = tokens[i]
            normTokens[i] = if (tok in 0 until vocabSize) tok else UNK_ID
        }

        // 1. Probe the shared 4-slot LRU cache under a short lock (exact hit or copy longest cached KV prefix).
        var bestPrefixSlot: CacheSlot? = null
        var startT = 0
        val workSlot: CacheSlot
        synchronized(cacheLock) {
            var bestPrefixLen = 0
            for (slot in sharedSlots) {
                if (slot.len == 0) continue
                val maxMatch = minOf(slot.len, len)
                var p = 0
                while (p < maxMatch && slot.tokens[p] == normTokens[p]) p++
                if (p == len && slot.len == len) {
                    slot.stamp = ++sharedClock
                    System.arraycopy(slot.h, 0, st.outH, 0, dModel)
                    return st.outH
                }
                // Never advance startT all the way to len: the last token t = len - 1 must run to produce `x` for finalNorm.
                val usablePrefix = minOf(p, len - 1)
                if (usablePrefix > bestPrefixLen) {
                    bestPrefixLen = usablePrefix
                    bestPrefixSlot = slot
                }
            }
            workSlot = freeSlots.removeLastOrNull() ?: CacheSlot(nLayers, maxCtx, dModel)
            val prefixSlot = bestPrefixSlot
            if (prefixSlot != null && bestPrefixLen > 0) {
                System.arraycopy(normTokens, 0, workSlot.tokens, 0, bestPrefixLen)
                val layerStride = maxCtx * dModel
                val copyFloats = bestPrefixLen * dModel
                for (l in 0 until nLayers) {
                    val base = l * layerStride
                    System.arraycopy(prefixSlot.kCache, base, workSlot.kCache, base, copyFloats)
                    System.arraycopy(prefixSlot.vCache, base, workSlot.vCache, base, copyFloats)
                }
                startT = bestPrefixLen
            }
        }

        // 2. Advance only the uncomputed steps `startT until len` completely lock-free on `workSlot`.
        val x = st.x
        val u = st.u
        val qkv = st.qkv
        val attOut = st.attOut
        val ffn = st.ffn
        val attScores = st.attScores
        val d = dModel
        val hd = headDim
        val nh = nHeads
        val layerStride = maxCtx * d
        val kCache = workSlot.kCache
        val vCache = workSlot.vCache

        for (t in startT until len) {
            val tok = normTokens[t]
            workSlot.tokens[t] = tok
            loadInputEmbedding(tok, t, x)
            for (l in 0 until nLayers) {
                val layer = layers[l]
                rmsNorm(x, layer.norm1, u)
                layer.wQkv.matVec(u, qkv)

                // Store K and V at position t in this layer's cache.
                val kvOff = l * layerStride + t * d
                System.arraycopy(qkv, d, kCache, kvOff, d)
                System.arraycopy(qkv, 2 * d, vCache, kvOff, d)

                // Causal multi-head self-attention over s = 0..t.
                val layerBase = l * layerStride
                for (h in 0 until nh) {
                    val hOff = h * hd
                    var maxScore = Float.NEGATIVE_INFINITY
                    for (s in 0..t) {
                        val kOff = layerBase + s * d + hOff
                        var dot = 0f
                        var j = 0
                        while (j < hd) {
                            dot += qkv[hOff + j] * kCache[kOff + j] +
                                qkv[hOff + j + 1] * kCache[kOff + j + 1] +
                                qkv[hOff + j + 2] * kCache[kOff + j + 2] +
                                qkv[hOff + j + 3] * kCache[kOff + j + 3]
                            j += 4
                        }
                        val sc = dot * invSqrtHeadDim
                        attScores[s] = sc
                        if (sc > maxScore) maxScore = sc
                    }
                    var sumExp = 0f
                    for (s in 0..t) {
                        val e = exp((attScores[s] - maxScore).toDouble()).toFloat()
                        attScores[s] = e
                        sumExp += e
                    }
                    val invSum = 1f / sumExp
                    for (j in 0 until hd) attOut[hOff + j] = 0f
                    for (s in 0..t) {
                        val w = attScores[s] * invSum
                        val vOff = layerBase + s * d + hOff
                        var j = 0
                        while (j < hd) {
                            attOut[hOff + j] += w * vCache[vOff + j]
                            attOut[hOff + j + 1] += w * vCache[vOff + j + 1]
                            attOut[hOff + j + 2] += w * vCache[vOff + j + 2]
                            attOut[hOff + j + 3] += w * vCache[vOff + j + 3]
                            j += 4
                        }
                    }
                }
                layer.wOut.matVecAdd(attOut, x)

                // Pre-norm SiLU FFN residual block.
                rmsNorm(x, layer.norm2, u)
                layer.wUp.matVec(u, ffn)
                for (j in 0 until ffnDim) {
                    val z = ffn[j]
                    ffn[j] = (z / (1.0 + exp((-z).toDouble()))).toFloat()
                }
                layer.wDown.matVecAdd(ffn, x)
            }
        }

        rmsNorm(x, finalNorm, workSlot.h)
        System.arraycopy(workSlot.h, 0, st.outH, 0, d)
        workSlot.len = len
        forwardStepsCounter.addAndGet((len - startT).toLong())

        // 3. Publish `workSlot` into the shared 4-slot LRU (avoiding evicting `bestPrefixSlot` so revision stays hot).
        synchronized(cacheLock) {
            for (slot in sharedSlots) {
                if (slot.len == len) {
                    var same = true
                    for (i in 0 until len) {
                        if (slot.tokens[i] != normTokens[i]) {
                            same = false
                            break
                        }
                    }
                    if (same) {
                        slot.stamp = ++sharedClock
                        if (freeSlots.size < MAX_FREE_SLOTS) {
                            workSlot.len = 0
                            freeSlots.addLast(workSlot)
                        }
                        return st.outH
                    }
                }
            }
            var dstIdx = -1
            var dstStamp = Long.MAX_VALUE
            for (i in sharedSlots.indices) {
                val slot = sharedSlots[i]
                if (slot !== bestPrefixSlot && slot.stamp < dstStamp) {
                    dstIdx = i
                    dstStamp = slot.stamp
                }
            }
            if (dstIdx < 0) dstIdx = 0
            val evicted = sharedSlots[dstIdx]
            workSlot.stamp = ++sharedClock
            sharedSlots[dstIdx] = workSlot
            if (freeSlots.size < MAX_FREE_SLOTS) {
                evicted.len = 0
                freeSlots.addLast(evicted)
            }
        }
        return st.outH
    }

    /**
     * Scores candidate neural token [neuralId] against cached context vector [h] directly from the mapped `EMBQ` table
     * (zero heap allocations, 4 INT8 weights per `ByteBuffer.getInt`). Returns [Float.NaN] for `<unk>` (0) or invalid IDs.
     */
    fun scoreCandidate(h: FloatArray, neuralId: Int): Float {
        if (neuralId <= UNK_ID || neuralId >= vocabSize) return Float.NaN
        val b = buf
        val scale = b.getFloat(embScalesOff + (neuralId shl 2))
        val bias = b.getFloat(embBiasOff + (neuralId shl 2))
        var off = embWeightsOff + neuralId * dModel
        var s0 = 0f
        var s1 = 0f
        var s2 = 0f
        var s3 = 0f
        var j = 0
        val d = dModel
        while (j < d) {
            val packed = b.getInt(off)
            s0 += packed.toByte().toInt() * h[j]
            s1 += (packed shr 8).toByte().toInt() * h[j + 1]
            s2 += (packed shr 16).toByte().toInt() * h[j + 2]
            s3 += (packed shr 24) * h[j + 3]
            off += 4
            j += 4
        }
        return ((s0 + s1) + (s2 + s3)) * scale + bias
    }

    private fun loadInputEmbedding(tok: Int, pos: Int, out: FloatArray) {
        val b = buf
        val scale = b.getFloat(embScalesOff + (tok shl 2)) * embScale
        var off = embWeightsOff + tok * dModel
        val pOff = pos * dModel
        val pEmb = posEmb
        var j = 0
        val d = dModel
        while (j < d) {
            val packed = b.getInt(off)
            out[j] = packed.toByte().toInt() * scale + pEmb[pOff + j]
            out[j + 1] = (packed shr 8).toByte().toInt() * scale + pEmb[pOff + j + 1]
            out[j + 2] = (packed shr 16).toByte().toInt() * scale + pEmb[pOff + j + 2]
            out[j + 3] = (packed shr 24) * scale + pEmb[pOff + j + 3]
            off += 4
            j += 4
        }
    }

    private fun rmsNorm(v: FloatArray, gain: FloatArray, out: FloatArray) {
        var sq = 0f
        var j = 0
        val d = dModel
        while (j < d) {
            val v0 = v[j]
            val v1 = v[j + 1]
            val v2 = v[j + 2]
            val v3 = v[j + 3]
            sq += v0 * v0 + v1 * v1 + v2 * v2 + v3 * v3
            j += 4
        }
        val invRms = (1.0 / sqrt((sq * invDModel + rmsEps).toDouble())).toFloat()
        j = 0
        while (j < d) {
            out[j] = v[j] * invRms * gain[j]
            out[j + 1] = v[j + 1] * invRms * gain[j + 1]
            out[j + 2] = v[j + 2] * invRms * gain[j + 2]
            out[j + 3] = v[j + 3] * invRms * gain[j + 3]
            j += 4
        }
    }

    private fun compareVocabEntry(id: Int, target: ByteArray, targetLen: Int): Int {
        val b = buf
        val len = b.get(vocabLenOff + id).toInt() and 0xFF
        val off = vocabBlobOff + vocabOff[id]
        val minLen = minOf(len, targetLen)
        for (i in 0 until minLen) {
            val a = b.get(off + i).toInt() and 0xFF
            val c = target[i].toInt() and 0xFF
            if (a != c) return a - c
        }
        return len - targetLen
    }

    private fun toUtf8(s: String, scratch: ByteArray): Pair<ByteArray, Int> {
        val n = s.length
        if (n <= scratch.size) {
            var ascii = true
            for (i in 0 until n) {
                val ch = s[i].code
                if (ch >= 0x80) {
                    ascii = false
                    break
                }
                scratch[i] = ch.toByte()
            }
            if (ascii) return scratch to n
        }
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        return bytes to bytes.size
    }

    companion object {
        private const val MAGIC = 0x524E4B4F // "OKNR" little-endian
        private const val HEADER_SIZE = 48
        private const val VERSION_1 = 1
        private const val CACHE_SLOTS = 4
        private const val MAX_FREE_SLOTS = 2

        const val UNK_ID = 0
        const val BOS_NL_ID = 1
        const val BOS_EN_ID = 2
        const val BOS_ID = 3
        const val FIRST_WORD_ID = 4

        /** Memory-maps [file] read-only and loads the reranker without copying `EMBQ` onto the heap. */
        fun load(file: File): NeuralReranker = FileInputStream(file).channel.use { ch ->
            load(ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size()), isHeapCopy = false)
        }

        /** Reads a model from [stream] into a heap array (enforcing [maxBytes] after checking the 48-byte header). */
        fun load(stream: InputStream, maxBytes: Long = Long.MAX_VALUE): NeuralReranker {
            val header = ByteArray(HEADER_SIZE)
            var read = 0
            while (read < HEADER_SIZE) {
                val n = stream.read(header, read, HEADER_SIZE - read)
                require(n > 0) { "truncated OKNR header" }
                read += n
            }
            val hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            require(hb.getInt(0) == MAGIC) { "bad OKNR magic" }
            val total = hb.getInt(24)
            require(total >= HEADER_SIZE && total.toLong() <= maxBytes) {
                "OKNR model size $total exceeds budget $maxBytes"
            }
            val data = ByteArray(total)
            System.arraycopy(header, 0, data, 0, HEADER_SIZE)
            var pos = HEADER_SIZE
            while (pos < total) {
                val n = stream.read(data, pos, total - pos)
                require(n > 0) { "truncated OKNR stream at $pos / $total" }
                pos += n
            }
            return load(ByteBuffer.wrap(data), isHeapCopy = true)
        }

        /** Loads an `OKNR` v1 model in place from [buffer] (supports mapped files and direct/sliced buffers). */
        fun load(buffer: ByteBuffer, isHeapCopy: Boolean = false): NeuralReranker {
            val b = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
            require(b.remaining() >= HEADER_SIZE) { "OKNR buffer too small: ${b.remaining()}" }
            require(b.getInt(0) == MAGIC) { "bad OKNR magic" }
            val version = b.getShort(4).toInt() and 0xFFFF
            require(version == VERSION_1) { "unsupported OKNR version $version" }
            val nsec = b.getShort(6).toInt() and 0xFFFF
            val vocabSize = b.getInt(8)
            val dModel = b.getShort(12).toInt() and 0xFFFF
            val nLayers = b.getShort(14).toInt() and 0xFFFF
            val nHeads = b.getShort(16).toInt() and 0xFFFF
            val ffnDim = b.getShort(18).toInt() and 0xFFFF
            val maxCtx = b.getShort(20).toInt() and 0xFFFF
            val totalBytes = b.getInt(24)
            val rmsEps = b.getFloat(28)
            val embScale = b.getFloat(32)

            require(totalBytes == b.remaining()) { "OKNR size mismatch: header=$totalBytes actual=${b.remaining()}" }
            require(vocabSize in FIRST_WORD_ID..65535) { "invalid vocabSize $vocabSize" }
            require(dModel > 0 && dModel % 4 == 0 && nHeads > 0 && dModel % nHeads == 0 && (dModel / nHeads) % 4 == 0) {
                "invalid dModel=$dModel nHeads=$nHeads"
            }
            require(ffnDim > 0 && ffnDim % 4 == 0 && nLayers > 0 && maxCtx > 0) {
                "invalid layers=$nLayers ffnDim=$ffnDim maxCtx=$maxCtx"
            }

            val sections = HashMap<String, Pair<Int, Int>>(nsec)
            for (i in 0 until nsec) {
                val rec = HEADER_SIZE + 12 * i
                val tag = String(byteArrayOf(b.get(rec), b.get(rec + 1), b.get(rec + 2), b.get(rec + 3)), StandardCharsets.US_ASCII)
                val off = b.getInt(rec + 4)
                val len = b.getInt(rec + 8)
                require(off >= 0 && len >= 0 && off.toLong() + len.toLong() <= totalBytes.toLong()) {
                    "section $tag out of bounds"
                }
                sections[tag] = off to len
            }

            // META
            val metaPair = sections["META"] ?: error("missing META section")
            val metaBytes = ByteArray(metaPair.second)
            for (i in metaBytes.indices) metaBytes[i] = b.get(metaPair.first + i)
            val metaJson = String(metaBytes, StandardCharsets.UTF_8)

            // VOCB
            val vocbPair = sections["VOCB"] ?: error("missing VOCB section")
            val vocabLenOff = vocbPair.first
            val vocabBlobOff = vocbPair.first + vocabSize
            val vocabOff = IntArray(vocabSize)
            var vPos = 0
            for (i in 0 until vocabSize) {
                vocabOff[i] = vPos
                vPos += b.get(vocabLenOff + i).toInt() and 0xFF
            }
            require(vocabSize + vPos == vocbPair.second) { "bad VOCB section size" }

            // EMBQ (stays in mapped ByteBuffer!)
            val embPair = sections["EMBQ"] ?: error("missing EMBQ section")
            val embWeightsBytes = vocabSize.toLong() * dModel.toLong()
            val expectedEmbBytes = embWeightsBytes + vocabSize.toLong() * 8L
            require(embPair.second.toLong() == expectedEmbBytes) {
                "bad EMBQ size: ${embPair.second} != $expectedEmbBytes"
            }
            val embWeightsOff = embPair.first
            val embScalesOff = embWeightsOff + embWeightsBytes.toInt()
            val embBiasOff = embScalesOff + vocabSize * 4

            // CORE (loaded into compact heap arrays)
            val corePair = sections["CORE"] ?: error("missing CORE section")
            var p = corePair.first
            fun readFloats(count: Int): FloatArray {
                val arr = FloatArray(count)
                for (i in 0 until count) {
                    arr[i] = b.getFloat(p)
                    p += 4
                }
                return arr
            }
            fun readQMat(rows: Int, cols: Int): QMat {
                val dataStart = p
                val n = rows * cols
                p += n
                val scales = readFloats(rows)
                val weightsT = FloatArray(n)
                for (r in 0 until rows) {
                    val sc = scales[r]
                    val srcBase = dataStart + r * cols
                    for (j in 0 until cols) {
                        weightsT[j * rows + r] = b.get(srcBase + j) * sc
                    }
                }
                return QMat(rows, cols, weightsT)
            }

            val posEmb = readFloats(maxCtx * dModel)
            val layers = Array(nLayers) {
                val norm1 = readFloats(dModel)
                val wQkv = readQMat(3 * dModel, dModel)
                val wOut = readQMat(dModel, dModel)
                val norm2 = readFloats(dModel)
                val wUp = readQMat(ffnDim, dModel)
                val wDown = readQMat(dModel, ffnDim)
                Layer(norm1, wQkv, wOut, norm2, wUp, wDown)
            }
            val finalNorm = readFloats(dModel)
            require(p == corePair.first + corePair.second) {
                "bad CORE size: consumed ${p - corePair.first} != ${corePair.second}"
            }

            return NeuralReranker(
                buf = b, version = version, vocabSize = vocabSize, dModel = dModel, nLayers = nLayers,
                nHeads = nHeads, ffnDim = ffnDim, maxCtx = maxCtx, rmsEps = rmsEps, embScale = embScale,
                metaJson = metaJson, totalBytes = totalBytes, vocabLenOff = vocabLenOff,
                vocabBlobOff = vocabBlobOff, vocabOff = vocabOff, embWeightsOff = embWeightsOff,
                embScalesOff = embScalesOff, embBiasOff = embBiasOff, posEmb = posEmb, layers = layers,
                finalNorm = finalNorm, isHeapCopy = isHeapCopy,
            )
        }
    }
}
