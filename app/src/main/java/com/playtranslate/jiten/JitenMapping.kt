package com.playtranslate.jiten

import com.playtranslate.model.DictionaryEntry
import com.playtranslate.model.HeadwordDisplay
import com.playtranslate.model.selectHeadword
import java.security.MessageDigest

/** The identity sent to Jiten's resolver and save endpoints: the page's
 *  displayed writing, the selected lemma's kana when it differs from that
 *  writing, and the surface the user actually saw. */
data class JitenWordIdentity(
    val packId: Int,
    val word: String,
    val reading: String?,
    val surface: String,
)

/** Jiten's `WordId` is the Japanese pack's JMdict `ent_seq` (`packId`);
 *  imported Yomitan entries have no pack id. */
fun jitenWordId(entry: DictionaryEntry): Int? =
    entry.packId?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()

fun jitenWordIdentity(
    entry: DictionaryEntry,
    display: HeadwordDisplay,
    lookupForm: String,
    readingHint: String?,
    surface: String?,
): JitenWordIdentity? {
    val packId = jitenWordId(entry) ?: return null
    val word = display.written
    val hw = entry.selectHeadword(lookupForm, lookupForm, readingHint)
    val reading = hw?.reading?.takeIf { it.isNotBlank() && it != word }
    val resolvedSurface = surface?.takeIf { it.isNotBlank() } ?: lookupForm
    return JitenWordIdentity(packId, word, reading, resolvedSurface)
}

/**
 * The Jiten identity of the dictionary row displayed as [display] for
 * [entry] (the box highlighter and the visible lens row use this one
 * construction): the displayed row's own reading selects the headword, so a
 * multi-reading entry's box and lens row agree even when the raw token lookup
 * hint was absent or different. [readingHint] only stands in when the
 * display carries no reading (kana-only/equal-to-writing rows).
 */
fun jitenDisplayedWordIdentity(
    entry: DictionaryEntry,
    display: HeadwordDisplay,
    lookupForm: String,
    readingHint: String?,
    surface: String?,
): JitenWordIdentity? = jitenWordIdentity(
    entry = entry,
    display = display,
    lookupForm = lookupForm,
    readingHint = display.reading ?: readingHint,
    surface = surface,
)

fun jitenStatusKinds(states: List<Int>?, tracked: Boolean): List<JitenStatusKind> {
    if (states == null) return if (tracked) listOf(JitenStatusKind.TRACKED) else emptyList()
    val set = states.toSet()
    if (set.isEmpty() || set.all { it == 0 }) return listOf(JitenStatusKind.NEW)
    val primary = when {
        3 in set -> JitenStatusKind.BLACKLISTED
        5 in set -> JitenStatusKind.MASTERED
        2 in set -> JitenStatusKind.MATURE
        1 in set -> JitenStatusKind.LEARNING
        4 in set -> JitenStatusKind.DUE
        6 in set -> JitenStatusKind.REDUNDANT
        else -> null
    }
    val result = mutableListOf<JitenStatusKind>()
    if (primary != null) result.add(primary)
    if (7 in set && primary != JitenStatusKind.SUSPENDED) result.add(JitenStatusKind.SUSPENDED)
    if (4 in set && primary != JitenStatusKind.DUE) result.add(JitenStatusKind.DUE)
    if (6 in set && primary != JitenStatusKind.REDUNDANT) result.add(JitenStatusKind.REDUNDANT)
    return result
}

/** Whether a word is already a member of Jiten for this account: tracked,
 *  present in an active study deck (including static decks with no FSRS
 *  card), or carrying any non-New state. */
fun jitenInJiten(
    states: List<Int>?,
    tracked: Boolean,
    decks: List<Int> = emptyList(),
): Boolean = tracked || decks.isNotEmpty() || states?.any { it != 0 } == true

fun JitenStatusSnapshot.inJiten(): Boolean = jitenInJiten(states, tracked, decks)

fun jitenStatusAction(states: List<Int>?): JitenStatusAction {
    if (states == null) return JitenStatusAction.NONE
    // Only known Jiten KnownState codes are actionable. An unknown code means
    // the response shape or vocabulary changed; refuse to write blind.
    if (states.any { it !in 0..7 }) return JitenStatusAction.NONE
    val set = states.toSet()
    if (3 in set || 7 in set || 6 in set) return JitenStatusAction.NONE
    return if (5 in set) JitenStatusAction.UNMASTER else JitenStatusAction.MASTER
}

fun formatJitenSentence(sentence: String?, targetSurface: String): String? {
    val cleaned = sentence?.trim()?.replace("**", "") ?: return null
    if (cleaned.isBlank() || targetSurface.isBlank()) return null
    val index = cleaned.indexOf(targetSurface)
    if (index < 0) return null
    val marked = cleaned.substring(0, index) +
        "**" + targetSurface + "**" +
        cleaned.substring(index + targetSurface.length)
    return marked.takeIf { it.length <= 150 }
}

fun staticJitenDecks(decks: List<JitenStudyDeck>): List<JitenStudyDeck> =
    decks.filter { it.deckType == 2 && it.isActive }

fun jitenAccountOwner(apiKey: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(apiKey.trim().toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(16)
