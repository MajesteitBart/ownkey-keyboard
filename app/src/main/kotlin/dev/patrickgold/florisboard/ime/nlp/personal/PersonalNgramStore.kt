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

import android.content.Context
import dev.patrickgold.florisboard.lib.devtools.flogError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Result entry of a next-word prediction query against the personal n-gram model.
 */
data class PersonalPrediction(
    val word: String,
    val score: Int,
)

/**
 * Pure in-memory bigram/trigram model learned from the user's own typing. All words are expected to be
 * normalized (lowercased, trimmed) by the caller. This class is not thread-safe by itself; synchronization
 * is handled by [PersonalNgramStore].
 */
class PersonalNgramModel(
    private val maxBigrams: Int = MAX_BIGRAMS_DEFAULT,
    private val maxTrigrams: Int = MAX_TRIGRAMS_DEFAULT,
) {
    companion object {
        const val MAX_BIGRAMS_DEFAULT = 6000
        const val MAX_TRIGRAMS_DEFAULT = 4000
        const val MAX_WORDS_DEFAULT = 6000
        private const val KEY_SEPARATOR = " "
        private const val EVICTION_HEADROOM_FACTOR = 1.2
    }

    private val bigrams = HashMap<String, Int>()
    private val continuationsByPrev = HashMap<String, HashMap<String, Int>>()
    private val cachedContinuationScores = HashMap<String, Map<String, Double>>()
    private val trigrams = HashMap<String, Int>()

    /** How often each word was typed and kept (only while autocorrect was on). Stored next to the pairs. */
    private val wordCounts = HashMap<String, Int>()

    val bigramCount: Int get() = bigrams.size
    val trigramCount: Int get() = trigrams.size

    /**
     * Records the word sequence ending at the most recently completed word. Only the final bigram and
     * trigram of [tokens] are recorded, so this should be called exactly once per completed word.
     */
    fun learn(tokens: List<String>, countWord: Boolean = true) {
        val last = tokens.lastOrNull() ?: return
        if (countWord && isLearnableWord(last)) {
            wordCounts.merge(last, 1, Int::plus)
            evictIfNecessary(wordCounts, MAX_WORDS_DEFAULT)
        }
        if (tokens.size < 2) return
        val word = tokens.last()
        val prev1 = tokens[tokens.size - 2]
        if (!isLearnableWord(word) || !isLearnableWord(prev1)) return

        bigrams.merge(prev1 + KEY_SEPARATOR + word, 1, Int::plus)
        continuationsByPrev.getOrPut(prev1) { HashMap() }.merge(word, 1, Int::plus)
        cachedContinuationScores.remove(prev1)
        if (evictIfNecessary(bigrams, maxBigrams)) {
            rebuildContinuationsIndex()
        }

        val prev2 = tokens.getOrNull(tokens.size - 3)
        if (prev2 != null && isLearnableWord(prev2)) {
            trigrams.merge(prev2 + KEY_SEPARATOR + prev1 + KEY_SEPARATOR + word, 1, Int::plus)
            evictIfNecessary(trigrams, maxTrigrams)
        }
    }

    /**
     * Predicts likely next words given the preceding one or two words. Trigram continuations are weighted
     * considerably higher than plain bigram continuations.
     */
    fun predictNext(prev2: String?, prev1: String, limit: Int): List<PersonalPrediction> {
        if (limit <= 0 || prev1.isBlank()) return emptyList()
        val scores = HashMap<String, Int>()
        continuationsByPrev[prev1]?.forEach { (word, count) ->
            scores.merge(word, count, Int::plus)
        }
        if (prev2 != null && prev2.isNotBlank()) {
            val trigramPrefix = prev2 + KEY_SEPARATOR + prev1 + KEY_SEPARATOR
            for ((key, count) in trigrams) {
                if (key.startsWith(trigramPrefix)) {
                    val word = key.substring(trigramPrefix.length)
                    scores.merge(word, count * 3, Int::plus)
                }
            }
        }
        return scores.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit)
            .map { PersonalPrediction(it.key, it.value) }
    }

    /**
     * Returns a score in [0.0, 1.0] expressing how strongly [word] has followed [prev1] in the user's
     * own typing. Used to context-boost current-word completion/correction candidates.
     */
    fun continuationScore(prev1: String, word: String): Double {
        if (prev1.isBlank() || word.isBlank()) return 0.0
        val count = continuationsByPrev[prev1]?.get(word) ?: return 0.0
        return count.toDouble() / (2.0 + count.toDouble())
    }

    /**
     * Returns an immutable cached snapshot of all learned continuation scores following [prev1], or [emptyMap] when
     * none exist. Rebuilt lazily only after [prev1] changes, avoiding per-keystroke map allocations.
     */
    fun continuationsAfter(prev1: String): Map<String, Double> {
        if (prev1.isBlank()) return emptyMap()
        cachedContinuationScores[prev1]?.let { return it }
        val followers = continuationsByPrev[prev1] ?: return emptyMap()
        if (followers.isEmpty()) return emptyMap()
        val result = HashMap<String, Double>(followers.size * 2)
        for ((word, count) in followers) {
            result[word] = count.toDouble() / (2.0 + count.toDouble())
        }
        cachedContinuationScores[prev1] = result
        return result
    }

    /** How often [word] was typed and kept, as far as this model remembers. */
    fun timesTyped(word: String): Int = wordCounts[word] ?: 0

    fun snapshotBigrams(): Map<String, Int> = HashMap(bigrams)
    fun snapshotWordCounts(): Map<String, Int> = HashMap(wordCounts)
    fun snapshotTrigrams(): Map<String, Int> = HashMap(trigrams)

    fun restore(bigramData: Map<String, Int>, trigramData: Map<String, Int>, wordCountData: Map<String, Int> = emptyMap()) {
        bigrams.clear()
        trigrams.clear()
        bigrams.putAll(bigramData)
        trigrams.putAll(trigramData)
        evictIfNecessary(bigrams, maxBigrams)
        rebuildContinuationsIndex()
        evictIfNecessary(trigrams, maxTrigrams)
        // Not rebuilt from the pairs: those also hold words typed while autocorrect was off.
        wordCounts.clear()
        wordCounts.putAll(wordCountData)
        evictIfNecessary(wordCounts, MAX_WORDS_DEFAULT)
    }

    fun clear() {
        bigrams.clear()
        continuationsByPrev.clear()
        cachedContinuationScores.clear()
        trigrams.clear()
        wordCounts.clear()
    }

    private fun rebuildContinuationsIndex() {
        continuationsByPrev.clear()
        cachedContinuationScores.clear()
        for ((key, count) in bigrams) {
            val split = key.indexOf(KEY_SEPARATOR)
            if (split <= 0 || split + 1 >= key.length) continue
            val prev1 = key.substring(0, split)
            val word = key.substring(split + 1)
            continuationsByPrev.getOrPut(prev1) { HashMap() }[word] = count
        }
    }

    private fun isLearnableWord(word: String): Boolean {
        if (word.isEmpty() || word.length > 24) return false
        return word.all { it.isLetter() || it == '\'' || it == '-' }
    }

    private fun evictIfNecessary(map: HashMap<String, Int>, maxSize: Int): Boolean {
        if (map.size <= (maxSize * EVICTION_HEADROOM_FACTOR).toInt()) return false
        val keep = map.entries
            .sortedByDescending { it.value }
            .take(maxSize)
        val retained = keep.associate { it.key to it.value }
        map.clear()
        map.putAll(retained)
        return true
    }
}

/**
 * Persistent, thread-safe wrapper around per-language [PersonalNgramModel]s. All learned data stays in a
 * local JSON file in the app's private storage and never leaves the device.
 */
class PersonalNgramStore(context: Context) {
    companion object {
        private const val FILE_NAME = "personal_ngrams_v1.json"
        private const val SAVE_DEBOUNCE_MS = 10_000L
        private const val MAX_SAVE_DEFER_MS = 30_000L
    }

    @Serializable
    private data class LanguageNgramData(
        val bigrams: Map<String, Int> = emptyMap(),
        val trigrams: Map<String, Int> = emptyMap(),
        val words: Map<String, Int> = emptyMap(),
    )

    @Serializable
    private data class NgramFileData(
        val version: Int = 1,
        val languages: Map<String, LanguageNgramData> = emptyMap(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val file = File(PersonalLearningFiles.dir(context), FILE_NAME)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutex = Mutex()
    private val models = HashMap<String, PersonalNgramModel>()
    private var isLoaded = false
    private var pendingSaveJob: Job? = null
    private var dirtySinceMs: Long = 0L

    /** With [countWord] off, the word pairs are learned but the word does not count as typed and kept. */
    suspend fun learn(language: String, tokens: List<String>, countWord: Boolean = true) {
        mutex.withLock {
            ensureLoadedLocked()
            modelForLocked(language).learn(tokens, countWord)
            scheduleSaveLocked()
        }
    }

    suspend fun predictNext(language: String, prev2: String?, prev1: String, limit: Int): List<PersonalPrediction> {
        mutex.withLock {
            ensureLoadedLocked()
            return modelForLocked(language).predictNext(prev2, prev1, limit)
        }
    }

    suspend fun continuationScore(language: String, prev1: String, word: String): Double {
        mutex.withLock {
            ensureLoadedLocked()
            return modelForLocked(language).continuationScore(prev1, word)
        }
    }

    suspend fun continuationsAfter(language: String, prev1: String): Map<String, Double> {
        mutex.withLock {
            ensureLoadedLocked()
            return modelForLocked(language).continuationsAfter(prev1)
        }
    }

    /**
     * Like [continuationsAfter], but never waits and never loads from disk. Safe to call on the main thread.
     */
    fun continuationsAfterIfLoaded(language: String, prev1: String): Map<String, Double> {
        if (!mutex.tryLock()) return emptyMap()
        try {
            if (!isLoaded) return emptyMap()
            return models[language.lowercase()]?.continuationsAfter(prev1) ?: emptyMap()
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Like [continuationScore], but never waits and never loads from disk: returns 0 while the store is busy or not
     * loaded yet. Safe to call on the main thread.
     */
    fun continuationScoreIfLoaded(language: String, prev1: String, word: String): Double {
        if (!mutex.tryLock()) return 0.0
        try {
            if (!isLoaded) return 0.0
            return models[language.lowercase()]?.continuationScore(prev1, word) ?: 0.0
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Like [PersonalNgramModel.timesTyped], but never waits and never loads from disk: returns 0 while the store is
     * busy or not loaded yet. Safe to call on the main thread.
     */
    fun timesTypedIfLoaded(language: String, word: String): Int {
        if (!mutex.tryLock()) return 0
        try {
            if (!isLoaded) return 0
            return models[language.lowercase()]?.timesTyped(word) ?: 0
        } finally {
            mutex.unlock()
        }
    }

    suspend fun clearAll() {
        mutex.withLock {
            models.values.forEach { it.clear() }
            models.clear()
            isLoaded = true
            pendingSaveJob?.cancel()
            pendingSaveJob = null
            dirtySinceMs = 0L
            try {
                file.delete()
            } catch (e: Exception) {
                flogError { "Failed deleting personal n-gram data: $e" }
            }
        }
    }

    private fun modelForLocked(language: String): PersonalNgramModel {
        return models.getOrPut(language.lowercase()) { PersonalNgramModel() }
    }

    private fun ensureLoadedLocked() {
        if (isLoaded) return
        isLoaded = true
        try {
            if (!file.exists()) return
            val data = json.decodeFromString<NgramFileData>(file.readText())
            for ((language, languageData) in data.languages) {
                modelForLocked(language).restore(languageData.bigrams, languageData.trigrams, languageData.words)
            }
        } catch (e: Exception) {
            flogError { "Failed loading personal n-gram data: $e" }
        }
    }

    private fun scheduleSaveLocked() {
        val nowMs = System.nanoTime() / 1_000_000L
        if (dirtySinceMs == 0L) dirtySinceMs = nowMs
        val maxRemainingMs = (dirtySinceMs + MAX_SAVE_DEFER_MS - nowMs).coerceAtLeast(0L)
        val delayMs = minOf(SAVE_DEBOUNCE_MS, maxRemainingMs)
        pendingSaveJob?.cancel()
        pendingSaveJob = scope.launch {
            delay(delayMs)
            saveNow()
        }
    }

    private suspend fun saveNow() {
        val data = mutex.withLock {
            dirtySinceMs = 0L
            NgramFileData(
                languages = models.mapValues { (_, model) ->
                    LanguageNgramData(
                        bigrams = model.snapshotBigrams(),
                        trigrams = model.snapshotTrigrams(),
                        words = model.snapshotWordCounts(),
                    )
                },
            )
        }
        try {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(NgramFileData.serializer(), data))
        } catch (e: Exception) {
            flogError { "Failed saving personal n-gram data: $e" }
        }
    }
}

internal object PersonalLearningFiles {
    fun dir(context: Context): File {
        return File(context.filesDir, "personal_learning").also { it.mkdirs() }
    }
}
