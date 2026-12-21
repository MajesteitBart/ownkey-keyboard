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

package dev.patrickgold.florisboard.ime.nlp.personal

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe

class PersonalNgramModelTest : FunSpec({
    test("learned bigram is predicted as next word") {
        val model = PersonalNgramModel()
        model.learn(listOf("see", "you", "tomorrow"))

        val predictions = model.predictNext(prev2 = null, prev1 = "you", limit = 5)

        predictions.map { it.word } shouldBe listOf("tomorrow")
    }

    test("repeated sequences increase prediction score") {
        val model = PersonalNgramModel()
        model.learn(listOf("good", "morning"))
        model.learn(listOf("good", "morning"))
        model.learn(listOf("good", "night"))

        val predictions = model.predictNext(prev2 = null, prev1 = "good", limit = 5)

        predictions.first().word shouldBe "morning"
        predictions.first().score shouldBeGreaterThan predictions.last().score
    }

    test("trigram context outranks pure bigram frequency") {
        val model = PersonalNgramModel()
        // "you too" typed more often overall...
        model.learn(listOf("you", "too"))
        model.learn(listOf("you", "too"))
        model.learn(listOf("you", "too"))
        // ...but "see you tomorrow" is the trigram context we are in.
        model.learn(listOf("see", "you", "tomorrow"))
        model.learn(listOf("see", "you", "tomorrow"))

        val predictions = model.predictNext(prev2 = "see", prev1 = "you", limit = 5)

        predictions.first().word shouldBe "tomorrow"
    }

    test("continuation score is positive for learned pairs and zero otherwise") {
        val model = PersonalNgramModel()
        model.learn(listOf("kind", "regards"))

        model.continuationScore("kind", "regards") shouldBeGreaterThan 0.0
        model.continuationScore("kind", "wishes") shouldBe 0.0
        model.continuationScore("warm", "regards") shouldBe 0.0
    }

    test("continuation score grows with repetition and stays below one") {
        val model = PersonalNgramModel()
        model.learn(listOf("kind", "regards"))
        val scoreAfterOne = model.continuationScore("kind", "regards")
        repeat(10) { model.learn(listOf("kind", "regards")) }
        val scoreAfterMany = model.continuationScore("kind", "regards")

        scoreAfterMany shouldBeGreaterThan scoreAfterOne
        (scoreAfterMany < 1.0) shouldBe true
    }

    test("tokens with digits or symbols are not learned") {
        val model = PersonalNgramModel()
        model.learn(listOf("call", "555123"))
        model.learn(listOf("visit", "foo.bar"))

        model.predictNext(prev2 = null, prev1 = "call", limit = 5).shouldBeEmpty()
        model.predictNext(prev2 = null, prev1 = "visit", limit = 5).shouldBeEmpty()
    }

    test("bigram storage is capped by eviction") {
        val model = PersonalNgramModel(maxBigrams = 10, maxTrigrams = 10)
        for (i in 0 until 100) {
            val word = buildString {
                var n = i
                repeat(3) {
                    append('a' + n % 26)
                    n /= 26
                }
            }
            model.learn(listOf(word, "next"))
        }
        // Distinct first words -> distinct bigrams; ensure the map does not grow unbounded.
        model.bigramCount shouldBeLessThanOrEqual 12
    }

    test("restore round trips learned data") {
        val model = PersonalNgramModel()
        model.learn(listOf("see", "you", "tomorrow"))

        val restored = PersonalNgramModel()
        restored.restore(model.snapshotBigrams(), model.snapshotTrigrams())

        restored.predictNext(prev2 = "see", prev1 = "you", limit = 5).map { it.word } shouldBe listOf("tomorrow")
    }

    test("counts how often a word was typed and kept") {
        val model = PersonalNgramModel()
        repeat(3) { model.learn(listOf("talk", "to", "bart")) }
        model.learn(listOf("bart"))
        model.timesTyped("bart") shouldBe 4
        model.timesTyped("to") shouldBe 0 // only the last word of each call is counted
        model.timesTyped("nobody") shouldBe 0
        model.learn(listOf("talk", "to", "b@rt"))
        model.timesTyped("b@rt") shouldBe 0
        // Typed with autocorrect off: the pair is learned, the word does not count as kept.
        model.learn(listOf("to", "teh"), countWord = false)
        model.timesTyped("teh") shouldBe 0

        // Counts are stored on their own; rebuilding them from the pairs would count "teh" typed with autocorrect off.
        val restored = PersonalNgramModel()
        restored.restore(model.snapshotBigrams(), model.snapshotTrigrams(), model.snapshotWordCounts())
        restored.timesTyped("bart") shouldBe 4
        restored.timesTyped("teh") shouldBe 0
        val fromOldFile = PersonalNgramModel()
        fromOldFile.restore(model.snapshotBigrams(), model.snapshotTrigrams())
        fromOldFile.timesTyped("bart") shouldBe 0
        restored.clear()
        restored.timesTyped("bart") shouldBe 0
    }

    test("continuationsAfter reflects learn, restore, eviction, and clear") {
        val model = PersonalNgramModel(maxBigrams = 2, maxTrigrams = 2)
        model.learn(listOf("kind", "regards"))
        model.learn(listOf("kind", "regards"))
        model.learn(listOf("kind", "wishes"))

        val afterKind = model.continuationsAfter("kind")
        afterKind.keys shouldBe setOf("regards", "wishes")
        afterKind["regards"]!! shouldBe model.continuationScore("kind", "regards")
        afterKind["wishes"]!! shouldBe model.continuationScore("kind", "wishes")
        model.continuationsAfter("unknown") shouldBe emptyMap()

        val restored = PersonalNgramModel(maxBigrams = 2, maxTrigrams = 2)
        restored.restore(model.snapshotBigrams(), model.snapshotTrigrams(), model.snapshotWordCounts())
        restored.continuationsAfter("kind") shouldBe afterKind

        // Trigger bigram eviction and verify continuations index matches the ground-truth bigram snapshot.
        restored.learn(listOf("alpha", "one"))
        restored.learn(listOf("beta", "two"))
        val expectedAfterKind = restored.snapshotBigrams()
            .filterKeys { it.startsWith("kind ") }
            .entries
            .associate { (pair, count) -> pair.removePrefix("kind ") to count.toDouble() / (2.0 + count.toDouble()) }
        restored.continuationsAfter("kind") shouldBe expectedAfterKind

        restored.clear()
        restored.continuationsAfter("kind") shouldBe emptyMap()
    }

    test("secondary indexes stay in sync across eviction, restore, and clear") {
        val model = PersonalNgramModel(maxBigrams = 4, maxTrigrams = 4)
        // Hot pair/trigram kept across eviction
        repeat(5) { model.learn(listOf("see", "you", "soon")) }
        // Cold entries to force eviction (headroom = 1.2 * 4 = 4 -> evicts at size 5)
        for (w in listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot")) {
            model.learn(listOf(w, "mid", "tail"))
        }

        model.hasContinuationsAfter("you") shouldBe true
        model.predictNext("see", "you", 5).map { it.word } shouldBe listOf("soon")
        model.continuationScore("you", "soon") shouldBeGreaterThan 0.0

        // Evicted entries must not linger in secondary indexes
        val snapshotBigrams = model.snapshotBigrams()
        val snapshotTrigrams = model.snapshotTrigrams()
        for (w in listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot")) {
            val expectedPresent = snapshotBigrams.keys.any { it.startsWith("$w ") }
            model.hasContinuationsAfter(w) shouldBe expectedPresent
            if (!expectedPresent) {
                model.predictNext(null, w, 5).shouldBeEmpty()
            }
        }

        // Restore rebuilds secondary indexes cleanly
        val restored = PersonalNgramModel(maxBigrams = 4, maxTrigrams = 4)
        restored.restore(snapshotBigrams, snapshotTrigrams)
        restored.hasContinuationsAfter("you") shouldBe true
        restored.predictNext("see", "you", 5).map { it.word } shouldBe listOf("soon")

        // Clear empties secondary indexes too
        restored.clear()
        restored.hasContinuationsAfter("you") shouldBe false
        restored.predictNext("see", "you", 5).shouldBeEmpty()
        restored.continuationScore("you", "soon") shouldBe 0.0
    }
})
