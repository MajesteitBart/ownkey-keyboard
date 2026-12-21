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

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.floats.shouldBeNaN
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.florisboard.lib.prediction.EngineConfig
import org.florisboard.lib.prediction.PredictionContext
import org.florisboard.lib.prediction.PredictionEngine
import org.florisboard.lib.prediction.TestNgramModel
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs

class NeuralRerankerTest : FunSpec({
    fun loadFixtureBytes(): ByteArray =
        checkNotNull(NeuralRerankerTest::class.java.getResourceAsStream("/ngram/tiny_reranker.bin")).use { it.readBytes() }

    fun loadReferenceJson() = Json.parseToJsonElement(
        checkNotNull(NeuralRerankerTest::class.java.getResourceAsStream("/ngram/tiny_reranker.json")).use {
            it.bufferedReader().readText()
        },
    ).jsonObject

    test("tiny_reranker: header, vocabulary and UTF-8 diacritic lookups match Python reference") {
        val ref = loadReferenceJson()
        val hdr = ref.getValue("header").jsonObject
        val reranker = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
        reranker.version shouldBe hdr.getValue("version").jsonPrimitive.int
        reranker.vocabSize shouldBe hdr.getValue("vocabSize").jsonPrimitive.int
        reranker.dModel shouldBe hdr.getValue("dModel").jsonPrimitive.int
        reranker.nLayers shouldBe hdr.getValue("nLayers").jsonPrimitive.int
        reranker.nHeads shouldBe hdr.getValue("nHeads").jsonPrimitive.int
        reranker.ffnDim shouldBe hdr.getValue("ffnDim").jsonPrimitive.int
        reranker.maxCtx shouldBe hdr.getValue("maxCtx").jsonPrimitive.int
        reranker.totalBytes shouldBe hdr.getValue("totalBytes").jsonPrimitive.int

        val vocab = ref.getValue("vocab").jsonArray.map { it.jsonPrimitive.content }
        vocab.size shouldBe reranker.vocabSize
        for (i in vocab.indices) {
            reranker.token(i) shouldBe vocab[i]
        }
        for (check in ref.getValue("lookupChecks").jsonArray) {
            val obj = check.jsonObject
            val w = obj.getValue("word").jsonPrimitive.content
            val expected = obj.getValue("id").jsonPrimitive.int
            withClue("lookup '$w'") {
                reranker.tokenId(w) shouldBe expected
            }
        }
    }

    test("tiny_reranker: hidden states and candidate logits match Python reference within 1e-4") {
        val ref = loadReferenceJson()
        val reranker = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
        for (caseEl in ref.getValue("cases").jsonArray) {
            val c = caseEl.jsonObject
            val name = c.getValue("name").jsonPrimitive.content
            val tokenIds = c.getValue("tokenIds").jsonArray.map { it.jsonPrimitive.int }.toIntArray()
            val expectedH = c.getValue("hidden").jsonArray.map { it.jsonPrimitive.double.toFloat() }
            val candIds = c.getValue("candidateIds").jsonArray.map { it.jsonPrimitive.int }
            val expectedLogits = c.getValue("candidateLogits").jsonArray.map { it.jsonPrimitive.double.toFloat() }

            val h = reranker.encodeContext(tokenIds, tokenIds.size).copyOf()
            h.size shouldBe expectedH.size
            for (j in h.indices) {
                withClue("$name hidden[$j]") {
                    abs(h[j] - expectedH[j]).toDouble() shouldBeLessThan 1e-4
                }
            }
            for (k in candIds.indices) {
                val got = reranker.scoreCandidate(h, candIds[k])
                withClue("$name logit[${candIds[k]}]") {
                    abs(got - expectedLogits[k]).toDouble() shouldBeLessThan 1e-4
                }
            }
            // <unk> returns NaN so callers fall back cleanly to pure n-gram score.
            reranker.scoreCandidate(h, NeuralReranker.UNK_ID).shouldBeNaN()
        }
    }

    test("incremental KV cache matches fresh full prefill across growing prefixes") {
        val ref = loadReferenceJson()
        val cases = ref.getValue("cases").jsonArray.map { it.jsonObject }
        val longest = cases.maxBy { it.getValue("tokenIds").jsonArray.size }
        val fullToks = longest.getValue("tokenIds").jsonArray.map { it.jsonPrimitive.int }.toIntArray()

        // Feed prefixes 1, 2, ..., N sequentially on one instance (exercising incremental KV-cache extension),
        // then shrink back down N-1, ..., 1 (exercising prefix-of-longer-slot lookups, e.g. new sentence start)
        // and compare each step against a fresh instance (cold full prefill).
        val incModel = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
        val seq = (1..fullToks.size).toList() + (fullToks.size - 1 downTo 1).toList()
        for (len in seq) {
            val freshModel = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
            val hInc = incModel.encodeContext(fullToks, len).copyOf()
            val hFresh = freshModel.encodeContext(fullToks, len).copyOf()
            for (j in hInc.indices) {
                withClue("prefix len=$len dim=$j") {
                    abs(hInc[j] - hFresh[j]).toDouble() shouldBeLessThan 1e-5
                }
            }
        }
        // Also test jumping straight from a long sequence to a strict shorter prefix that was never cached before.
        val jumpModel = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
        jumpModel.encodeContext(fullToks, fullToks.size)
        for (len in (fullToks.size - 1) downTo 1) {
            val freshModel = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
            val hJump = jumpModel.encodeContext(fullToks, len).copyOf()
            val hFresh = freshModel.encodeContext(fullToks, len).copyOf()
            for (j in hJump.indices) {
                withClue("shrink-jump len=$len dim=$j") {
                    abs(hJump[j] - hFresh[j]).toDouble() shouldBeLessThan 1e-5
                }
            }
        }
    }

    test("direct sliced ByteBuffer, stream load, budget enforcement and concurrent access") {
        val raw = loadFixtureBytes()
        val ref = loadReferenceJson()
        val c0 = ref.getValue("cases").jsonArray[0].jsonObject
        val toks = c0.getValue("tokenIds").jsonArray.map { it.jsonPrimitive.int }.toIntArray()
        val expectedH = c0.getValue("hidden").jsonArray.map { it.jsonPrimitive.double.toFloat() }

        // Direct buffer starting at non-zero offset.
        val padded = ByteBuffer.allocateDirect(raw.size + 64)
        padded.position(24)
        padded.put(raw)
        padded.position(24)
        padded.limit(24 + raw.size)
        val directModel = NeuralReranker.load(padded)

        // Stream load within budget vs over budget.
        val streamModel = raw.inputStream().use { NeuralReranker.load(it, maxBytes = raw.size.toLong()) }
        shouldThrow<IllegalArgumentException> {
            raw.inputStream().use { NeuralReranker.load(it, maxBytes = raw.size.toLong() - 1L) }
        }

        val pool = Executors.newFixedThreadPool(6)
        try {
            val tasks = (0 until 24).map { idx ->
                Callable {
                    val m = if (idx % 2 == 0) directModel else streamModel
                    val h = m.encodeContext(toks, toks.size).copyOf()
                    for (j in h.indices) {
                        abs(h[j] - expectedH[j]).toDouble() shouldBeLessThan 1e-4
                    }
                    true
                }
            }
            pool.invokeAll(tasks).forEach { it.get() shouldBe true }
        } finally {
            pool.shutdownNow()
        }
    }

    test("PredictionEngine binds and reranks next-word, completions and autocorrect without crashing") {
        val reranker = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
        val en = TestNgramModel(
            "en",
            unigrams = mapOf(
                "i" to 5000L, "you" to 4000L, "know" to 3000L, "can" to 3500L,
                "see" to 2500L, "good" to 2000L, "morning" to 1500L, "home" to 1800L, "time" to 2200L,
            ),
            bigrams = mapOf(
                (TestNgramModel.BOS to "i") to 1000L, (TestNgramModel.BOS to "good") to 800L,
                ("good" to "morning") to 600L, ("i" to "know") to 500L, ("i" to "can") to 400L,
            ),
        )
        val base = PredictionEngine(listOf(en))
        val withNn = base.withReranker(reranker)
        val disabled = withNn.withConfig(withNn.config.copy(neuralEnabled = false))

        // Disabled neural produces bit-identical results to no reranker.
        val ctx = PredictionContext(listOf("good"))
        disabled.suggest(ctx, "").candidates.map { it.word } shouldBe base.suggest(ctx, "").candidates.map { it.word }
        disabled.suggest(ctx, "mo").candidates.map { it.word } shouldBe base.suggest(ctx, "mo").candidates.map { it.word }

        // Enabled neural produces valid candidates and completions.
        val nw = withNn.suggest(ctx, "")
        nw.candidates.isNotEmpty() shouldBe true
        val compl = withNn.suggest(ctx, "mo")
        compl.candidates.any { it.word == "morning" } shouldBe true
        // Autocorrect still fixes obvious typo.
        withNn.suggest(ctx, "mornign").autocorrect?.word shouldBe "morning"
    }

    test("shared KV cache and context snapshots reuse prefill across worker threads and derived engines") {
        val ref = loadReferenceJson()
        val cases = ref.getValue("cases").jsonArray.map { it.jsonObject }
        val longest = cases.maxBy { it.getValue("tokenIds").jsonArray.size }
        val fullToks = longest.getValue("tokenIds").jsonArray.map { it.jsonPrimitive.int }.toIntArray()
        require(fullToks.size >= 3)

        val reranker = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
        val prefixLen = fullToks.size - 1
        fun <T> onFreshThread(block: () -> T): T {
            var result: T? = null
            var error: Throwable? = null
            val thread = Thread {
                try {
                    result = block()
                } catch (t: Throwable) {
                    error = t
                }
            }
            thread.start()
            thread.join()
            error?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }

        // Thread 1 computes the prefix from scratch.
        val h1 = onFreshThread { reranker.encodeContext(fullToks, prefixLen).copyOf() }
        reranker.forwardSteps shouldBe prefixLen.toLong()

        // A brand-new thread requesting the exact same prefix must hit the shared KV cache (0 forward steps).
        val h2 = onFreshThread { reranker.encodeContext(fullToks, prefixLen).copyOf() }
        reranker.forwardSteps shouldBe prefixLen.toLong()
        h2.toList() shouldBe h1.toList()

        // Extending by 1 token on another fresh thread must only compute 1 incremental step, not a full prefill.
        val hExt = onFreshThread { reranker.encodeContext(fullToks, fullToks.size).copyOf() }
        reranker.forwardSteps shouldBe (prefixLen + 1).toLong()

        val fresh = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
        val hCold = fresh.encodeContext(fullToks, fullToks.size).copyOf()
        for (j in hExt.indices) {
            abs(hExt[j] - hCold[j]).toDouble() shouldBeLessThan 1e-5
        }

        // PredictionEngine shares ContextSnapshot + neuralH across nextWord (baseConfig) and score (derived config) on different threads.
        val en = TestNgramModel(
            "en",
            unigrams = mapOf(
                "i" to 5000L, "you" to 4000L, "good" to 2000L, "morning" to 1500L, "monday" to 1200L,
            ),
            bigrams = mapOf(
                (TestNgramModel.BOS to "good") to 800L, ("good" to "morning") to 600L, ("good" to "monday") to 400L,
            ),
        )
        val engineReranker = NeuralReranker.load(ByteBuffer.wrap(loadFixtureBytes()))
        val baseEngine = PredictionEngine(listOf(en), reranker = engineReranker)
        val derivedEngine = baseEngine.withConfig(baseEngine.config.copy(deltaKnown = baseEngine.config.deltaKnown + 0.5))
        val ctx = PredictionContext(listOf("good"))

        onFreshThread { baseEngine.suggest(ctx, "") }
        val stepsAfterNextWord = engineReranker.forwardSteps
        (stepsAfterNextWord > 0L) shouldBe true

        // Keystrokes on derivedEngine across fresh threads must reuse the cached neuralH with 0 extra forward steps.
        onFreshThread { derivedEngine.suggest(ctx, "m") }
        onFreshThread { derivedEngine.suggest(ctx, "mo") }
        onFreshThread { derivedEngine.suggest(ctx, "mornign") }
        engineReranker.forwardSteps shouldBe stepsAfterNextWord
    }

    test("shared KV cache stays exact under 8-thread overlapping-prefix contention") {
        val raw = loadFixtureBytes()
        val ref = loadReferenceJson()
        val cases = ref.getValue("cases").jsonArray.map { it.jsonObject }
        val longest = cases.maxBy { it.getValue("tokenIds").jsonArray.size }
        val fullToks = longest.getValue("tokenIds").jsonArray.map { it.jsonPrimitive.int }.toIntArray()
        require(fullToks.size >= 4)

        val expectedByLen = (1..fullToks.size).associateWith { len ->
            NeuralReranker.load(ByteBuffer.wrap(raw)).encodeContext(fullToks, len).copyOf()
        }
        val shared = NeuralReranker.load(ByteBuffer.wrap(raw))
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (0 until 8).map { worker ->
                Callable {
                    for (iter in 0 until 24) {
                        val len = ((worker + iter) % fullToks.size) + 1
                        val got = shared.encodeContext(fullToks, len).copyOf()
                        val expected = expectedByLen.getValue(len)
                        for (j in got.indices) {
                            abs(got[j] - expected[j]).toDouble() shouldBeLessThan 1e-5
                        }
                    }
                    true
                }
            }
            pool.invokeAll(tasks).forEach { it.get() shouldBe true }
        } finally {
            pool.shutdownNow()
        }
    }
})
