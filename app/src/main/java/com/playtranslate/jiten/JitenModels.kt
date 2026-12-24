package com.playtranslate.jiten

import kotlinx.serialization.Serializable

/** A word's Jiten identity: JMdict `ent_seq` plus Jiten's form index. */
@Serializable
data class JitenKey(val wordId: Int, val readingIndex: Int)

/** What the app knows about a word's Jiten status. [states] are Jiten
 *  `KnownState` ints, null when the word has not been read authoritatively;
 *  [tracked] comes from the synced tracking set; [authoritative] marks a
 *  per-word authenticated read (a public `[0]` is never trusted); [decks]
 *  are the active study-deck ids Jiten reports for the word (a static-deck
 *  membership can exist without any FSRS state). */
data class JitenStatusSnapshot(
    val states: List<Int>?,
    val tracked: Boolean,
    val authoritative: Boolean,
    val decks: List<Int> = emptyList(),
)

/** Outcome of a Jiten status action. [applied] is true once the set-state
 *  request succeeded; [states] is the re-read live state (null when the
 *  read-back failed) or the live state that made the action a no-op;
 *  [authoritative] is true only when the post-action lookup was a current
 *  live read with aligned states and decks (never cache fallback). */
data class JitenStatusUpdate(
    val applied: Boolean,
    val states: List<Int>?,
    val tracked: Boolean,
    val decks: List<Int> = emptyList(),
    val authoritative: Boolean = false,
)

/** One authenticated `reader/lookup-vocabulary` row: the word's known
 *  states and its active study-deck memberships. */
data class JitenLookupRow(
    val states: List<Int>,
    val decks: List<Int>,
)

/** FSRS grades for Jiten's `srs/review` endpoint. */
enum class JitenReviewRating(val rating: Int) {
    AGAIN(1),
    HARD(2),
    GOOD(3),
    EASY(4);

    val value: Int get() = rating
}

@Serializable
data class JitenReviewRequest(
    val wordId: Int,
    val readingIndex: Int,
    val rating: Int,
    val clientRequestId: String,
)

/** A resolved Jiten key together with the status snapshot observed for it. */
data class JitenResolvedStatus(
    val key: JitenKey,
    val snapshot: JitenStatusSnapshot,
)

/** One signed-in Jiten session. [generation] invalidates caches and
 *  in-flight reads when the account changes; [deckRevision] invalidates save
 *  tokens on any deck selection, so changing A → B → A cannot revive an old
 *  token for A. */
data class JitenSession(
    val generation: Long,
    val apiKey: String,
    val owner: String,
    val deckId: Int,
    val deckRevision: Long,
) {
    /** Never render the raw API key; logs and diagnostics interpolate this. */
    override fun toString(): String =
        "JitenSession(generation=$generation, apiKey=[redacted], owner=$owner, " +
            "deckId=$deckId, deckRevision=$deckRevision)"
}

/** Tracked-word count and last successful sync time for one account session. */
data class JitenSyncStats(
    val trackedCount: Int,
    val lastSyncAt: Long,
)

@Serializable
data class JitenKnownAmount(
    val young: Int = 0,
    val mature: Int = 0,
    val mastered: Int = 0,
    val blacklisted: Int = 0,
)

@Serializable
data class JitenStudyDeck(
    val userStudyDeckId: Int,
    val name: String = "",
    val deckType: Int = 0,
    val isActive: Boolean = true,
)

@Serializable
data class JitenFrequency(
    val global: JitenFrequencyEntry = JitenFrequencyEntry(),
)

@Serializable
data class JitenFrequencyEntry(
    val rank: Int = 0,
    val percentage: Double = 0.0,
    val amount: Int = 0,
)

@Serializable
data class JitenResolveWordsRequest(
    val pairs: List<JitenResolvePair>,
    val parseWords: Boolean = false,
)

@Serializable
data class JitenResolvePair(
    val word: String,
    val reading: String? = null,
)

@Serializable
data class JitenResolveWordsResponse(
    val resolved: List<JitenResolvedWord> = emptyList(),
)

@Serializable
data class JitenResolvedWord(
    val word: String = "",
    val reading: String = "",
    val wordId: Int = 0,
    /** Jiten's form index (0..255); null when the response omitted it. */
    val readingIndex: Int? = null,
)

@Serializable
data class JitenAddDeckWordRequest(
    val wordId: Int,
    val readingIndex: Int,
    val occurrences: Int = 1,
    val sentence: String? = null,
    val source: String? = null,
)

@Serializable
data class JitenAddDeckWordResponse(
    val success: Boolean = false,
    val sentenceStored: Boolean? = null,
    val sentenceLimitReached: Boolean = false,
)

@Serializable
data class JitenSetVocabularyStateRequest(
    val wordId: Int,
    val readingIndex: Int,
    val state: String,
)

@Serializable
data class JitenLookupVocabularyRequest(
    val words: List<List<Int>>,
)

@Serializable
data class JitenLookupVocabularyResponse(
    val result: List<List<Int>> = emptyList(),
    val decks: List<List<Int>> = emptyList(),
)

enum class JitenStatusKind {
    NEW, MASTERED, MATURE, LEARNING, DUE, BLACKLISTED, SUSPENDED, REDUNDANT, TRACKED
}

enum class JitenStatusAction { MASTER, UNMASTER, NONE }
