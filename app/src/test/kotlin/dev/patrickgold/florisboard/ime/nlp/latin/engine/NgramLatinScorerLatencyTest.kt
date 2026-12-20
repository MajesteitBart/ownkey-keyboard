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

package dev.patrickgold.florisboard.ime.nlp.latin.engine

import dev.patrickgold.florisboard.ime.nlp.latin.HighCertaintyAutocorrectPolicy
import dev.patrickgold.florisboard.ime.nlp.latin.engine.benchmark.AutocorrectBenchmark
import dev.patrickgold.florisboard.ime.nlp.latin.engine.benchmark.BenchmarkData
import dev.patrickgold.florisboard.ime.nlp.latin.engine.benchmark.BenchmarkPolicies
import dev.patrickgold.florisboard.ime.nlp.latin.engine.benchmark.BenchmarkSets
import dev.patrickgold.florisboard.ime.nlp.personal.PersonalNgramModel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlin.system.measureNanoTime

/**
 * JVM latency and correctness checks for app-layer NLP hot paths:
 * - [NoisyChannelLatinScorer.scoreSplitsOnly] vs full [NoisyChannelLatinScorer.score] on unknown 4+ char prefixes
 * - [NgramLatinScorer.score] end-to-end latency & run-together split accuracy
 * - [PersonalNgramModel.predictNext] on a full-capacity model
 */
class NgramLatinScorerLatencyTest : FunSpec({
    val noisy = NoisyChannelLatinScorer()
    val scorer = NgramTestEngines.scorer(fallback = noisy)
    val policy = HighCertaintyAutocorrectPolicy()

    fun percentileMicros(sortedNanos: List<Long>, p: Double): Double {
        if (sortedNanos.isEmpty()) return 0.0
        val idx = ((sortedNanos.size - 1) * p).toInt().coerceIn(0, sortedNanos.lastIndex)
        return sortedNanos[idx] / 1_000.0
    }

    test("scoreSplitsOnly is dramatically faster than full NoisyChannelLatinScorer.score on unknown 4+ char prefixes") {
        val nlEn = BenchmarkData.nlEn()
        val enOnly = BenchmarkData.enOnly()
        val unknownPrefixes = listOf(
            nlEn to ("verg" to "ik heb een verg"),
            nlEn to ("verga" to "ik heb een verga"),
            nlEn to ("vergad" to "ik heb een vergad"),
            nlEn to ("vergade" to "ik heb een vergade"),
            nlEn to ("vergader" to "ik heb een vergader"),
            nlEn to ("vergaderi" to "ik heb een vergaderi"),
            nlEn to ("mischien" to "ik denk mischien"),
            nlEn to ("Voxtral" to "ik gebruik Voxtral"),
            nlEn to ("natuurlik" to "dat is natuurlijk natuurlik"),
            nlEn to ("webhook" to "check de webhook"),
            enOnly to ("becuase" to "I left becuase"),
            enOnly to ("thnaks" to "many thnaks"),
            enOnly to ("tomorow" to "see you tomorow"),
            enOnly to ("configur" to "edit the configur"),
            enOnly to ("implemen" to "we should implemen"),
            enOnly to ("theat" to "I saw theat"),
            enOnly to ("withe" to "come withe"),
            enOnly to ("thisis" to "I think thisis"),
            enOnly to ("ofthe" to "the end ofthe"),
            nlEn to ("ikben" to "ja ikben"),
        )

        val requests = unknownPrefixes.map { (langs, pair) ->
            LatinScoringRequest(
                rawInput = pair.first,
                primaryLocale = langs.first().locale,
                languages = langs,
                textBeforeSelection = pair.second,
                maxCandidateCount = 8,
                policy = policy,
            )
        }

        // Warmup JIT for all three paths
        repeat(10) {
            for (req in requests) {
                noisy.score(req, LatinScoringHooks.None)
                noisy.scoreSplitsOnly(req, LatinScoringHooks.None)
                scorer.score(req, LatinScoringHooks.None)
            }
        }

        val fullSplitSamples = ArrayList<Long>(requests.size * 10)
        val fastSplitSamples = ArrayList<Long>(requests.size * 10)
        val ngramEndToEndSamples = ArrayList<Long>(requests.size * 10)
        repeat(10) {
            for (req in requests) {
                fullSplitSamples.add(measureNanoTime { noisy.score(req, LatinScoringHooks.None) })
                fastSplitSamples.add(measureNanoTime { noisy.scoreSplitsOnly(req, LatinScoringHooks.None) })
                ngramEndToEndSamples.add(measureNanoTime { scorer.score(req, LatinScoringHooks.None) })
            }
        }
        fullSplitSamples.sort()
        fastSplitSamples.sort()
        ngramEndToEndSamples.sort()

        val fullMean = fullSplitSamples.average() / 1_000.0
        val fastMean = fastSplitSamples.average() / 1_000.0
        val ngramMean = ngramEndToEndSamples.average() / 1_000.0
        val speedup = fullMean / fastMean.coerceAtLeast(0.001)
        println(
            "Split path BEFORE (full NoisyChannel.score, n=${fullSplitSamples.size}): " +
                "mean=${"%.1f".format(fullMean)} us, p50=${"%.1f".format(percentileMicros(fullSplitSamples, 0.50))} us, " +
                "p95=${"%.1f".format(percentileMicros(fullSplitSamples, 0.95))} us"
        )
        println(
            "Split path AFTER (scoreSplitsOnly, n=${fastSplitSamples.size}): " +
                "mean=${"%.1f".format(fastMean)} us, p50=${"%.1f".format(percentileMicros(fastSplitSamples, 0.50))} us, " +
                "p95=${"%.1f".format(percentileMicros(fastSplitSamples, 0.95))} us (speedup=${"%.1f".format(speedup)}x)"
        )
        println(
            "NgramLatinScorer.score end-to-end (n=${ngramEndToEndSamples.size}): " +
                "mean=${"%.1f".format(ngramMean)} us, p50=${"%.1f".format(percentileMicros(ngramEndToEndSamples, 0.50))} us, " +
                "p95=${"%.1f".format(percentileMicros(ngramEndToEndSamples, 0.95))} us"
        )

        // scoreSplitsOnly must be at least 10x faster than full NoisyChannel.score on unknown 4+ char prefixes
        fastMean shouldBeLessThan (fullMean / 10.0)

        // Verify run-together splits and non-split typos
        val bench = AutocorrectBenchmark(scorer, BenchmarkPolicies.default())
        val rtEn = bench.evaluateTypos("run-together EN", enOnly, BenchmarkSets.runTogetherEn)
        val rtNl = bench.evaluateTypos("run-together NL+EN", nlEn, BenchmarkSets.runTogetherNl)
        println(
            "run-together EN: right=${"%.1f".format(rtEn.rightPct)}%, wrong=${"%.1f".format(rtEn.wrongPct)}%, p95=${rtEn.p95Micros} us"
        )
        println(
            "run-together NL+EN: right=${"%.1f".format(rtNl.rightPct)}%, wrong=${"%.1f".format(rtNl.wrongPct)}%, p95=${rtNl.p95Micros} us"
        )

        // Sanity checks on critical split vs 1-edit cases
        scorer.score(
            LatinScoringRequest("thisis", enOnly.first().locale, enOnly, "I think thisis", 8, policy),
            LatinScoringHooks.None,
        ).firstOrNull { it.isAutoCommit }?.text shouldBe "this is"
        scorer.score(
            LatinScoringRequest("ofthe", enOnly.first().locale, enOnly, "the end ofthe", 8, policy),
            LatinScoringHooks.None,
        ).firstOrNull { it.isAutoCommit }?.text shouldBe "of the"
        scorer.score(
            LatinScoringRequest("ikben", nlEn.first().locale, nlEn, "ja ikben", 8, policy),
            LatinScoringHooks.None,
        ).firstOrNull { it.isAutoCommit }?.text shouldBe "ik ben"
        // 1-edit typos whose letters also form two common words must NOT be falsely split
        scorer.score(
            LatinScoringRequest("theat", enOnly.first().locale, enOnly, "I saw theat", 8, policy),
            LatinScoringHooks.None,
        ).firstOrNull { it.isAutoCommit }?.text shouldBe "that"
        scorer.score(
            LatinScoringRequest("withe", enOnly.first().locale, enOnly, "come withe", 8, policy),
            LatinScoringHooks.None,
        ).firstOrNull { it.isAutoCommit }?.text shouldBe "with"
    }

    test("PersonalNgramModel.predictNext is O(1) indexed even at full capacity (6000 bigrams + 4000 trigrams)") {
        val model = PersonalNgramModel()
        fun wordFor(n: Int): String = buildString {
            var v = n
            repeat(5) {
                append('a' + (v % 26))
                v /= 26
            }
        }
        for (i in 0 until 6000) {
            val prev1 = wordFor(i / 3)
            val word = wordFor(10_000 + i)
            if (i < 4000) {
                val prev2 = wordFor(20_000 + i / 2)
                model.learn(listOf(prev2, prev1, word))
            } else {
                model.learn(listOf(prev1, word))
            }
        }
        val queryPrev1 = wordFor(100)
        val queryPrev2 = wordFor(20_000 + 150)

        // Warmup
        repeat(200) {
            model.predictNext(queryPrev2, queryPrev1, 5)
        }

        val samples = ArrayList<Long>(500)
        repeat(500) {
            val ns = measureNanoTime {
                model.predictNext(queryPrev2, queryPrev1, 5)
            }
            samples.add(ns)
        }
        samples.sort()
        val meanUs = samples.average() / 1_000.0
        val p50Us = percentileMicros(samples, 0.50)
        val p95Us = percentileMicros(samples, 0.95)
        println(
            "PersonalNgramModel.predictNext (bigrams=${model.bigramCount}, trigrams=${model.trigramCount}, n=${samples.size}): " +
                "mean=${"%.2f".format(meanUs)} us, p50=${"%.2f".format(p50Us)} us, p95=${"%.2f".format(p95Us)} us"
        )
        model.predictNext(queryPrev2, queryPrev1, 5).isNotEmpty() shouldBe true
        // Indexed lookup must stay well under 50 us p95 (old linear scan was ~450 us)
        p95Us shouldBeLessThan 50.0
    }
})
