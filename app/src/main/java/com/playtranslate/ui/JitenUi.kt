package com.playtranslate.ui

import android.content.Context
import androidx.annotation.StringRes
import com.playtranslate.R
import com.playtranslate.jiten.JitenSaveOutcome
import com.playtranslate.jiten.JitenStatusAction
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenStatusUpdate
import com.playtranslate.language.SourceLangId

@StringRes
fun jitenStatusRes(kind: JitenStatusKind): Int = when (kind) {
    JitenStatusKind.NEW -> R.string.jiten_status_new
    JitenStatusKind.MASTERED -> R.string.jiten_status_mastered
    JitenStatusKind.MATURE -> R.string.jiten_status_mature
    JitenStatusKind.LEARNING -> R.string.jiten_status_learning
    JitenStatusKind.DUE -> R.string.jiten_status_due
    JitenStatusKind.BLACKLISTED -> R.string.jiten_status_blacklisted
    JitenStatusKind.SUSPENDED -> R.string.jiten_status_suspended
    JitenStatusKind.REDUNDANT -> R.string.jiten_status_redundant
    JitenStatusKind.TRACKED -> R.string.jiten_status_tracked
}

/** The status pill label, or null when there is no status to show. */
fun jitenStatusText(ctx: Context, kinds: List<JitenStatusKind>): String? {
    if (kinds.isEmpty()) return null
    val joined = kinds.joinToString(" · ") { ctx.getString(jitenStatusRes(it)) }
    return ctx.getString(R.string.jiten_status_prefix, joined)
}

/** Localized date+time label for the last successful known-words sync. */
fun formatJitenSyncTime(ctx: Context, atMs: Long): String {
    val locale = ctx.resources.configuration.locales[0] ?: java.util.Locale.getDefault()
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMdHm")
    return java.text.SimpleDateFormat(pattern, locale).format(java.util.Date(atMs))
}

@StringRes
fun jitenStatusActionRes(action: JitenStatusAction): Int = when (action) {
    JitenStatusAction.MASTER -> R.string.jiten_status_action_master
    JitenStatusAction.UNMASTER -> R.string.jiten_status_action_unmaster
    JitenStatusAction.NONE -> 0
}

/** Toast for a completed status action, distinguishing a read-back failure
 *  ("Updated in Jiten") from an unchanged state. */
@StringRes
fun jitenStatusUpdateToastRes(requested: JitenStatusAction, update: JitenStatusUpdate): Int {
    if (!update.applied) return R.string.jiten_status_changed
    val states = update.states ?: return R.string.jiten_status_updated
    return when (requested) {
        JitenStatusAction.MASTER ->
            if (5 in states) R.string.jiten_status_mastered_toast
            else R.string.jiten_status_unchanged
        JitenStatusAction.UNMASTER ->
            if (5 !in states) R.string.jiten_status_unmastered_toast
            else R.string.jiten_status_unchanged
        JitenStatusAction.NONE -> R.string.jiten_status_unchanged
    }
}

fun showJitenWordAction(
    configured: Boolean,
    deckId: Int,
    sourceLangId: SourceLangId,
    deckActive: Boolean = false,
): Boolean = configured && deckId >= 0 && deckActive && sourceLangId == SourceLangId.JA

@StringRes
fun jitenSaveOutcomeRes(outcome: JitenSaveOutcome): Int = when (outcome) {
    is JitenSaveOutcome.Added -> when {
        outcome.sentenceSkipped -> R.string.jiten_saved_sentence_skipped
        outcome.sentenceLimitReached -> R.string.jiten_saved_sentence_limit
        outcome.sentenceStored == true -> R.string.jiten_saved_word_with_sentence
        outcome.sentenceStored == false -> R.string.jiten_saved_sentence_not_stored
        else -> R.string.jiten_saved_word
    }
    JitenSaveOutcome.NoDeck -> R.string.jiten_save_no_deck
    JitenSaveOutcome.DeckMissing -> R.string.jiten_save_deck_missing
    JitenSaveOutcome.WordNotResolved -> R.string.jiten_save_word_not_found
    JitenSaveOutcome.AlreadyInDeck -> R.string.jiten_save_failed
    JitenSaveOutcome.PreflightFailed -> R.string.jiten_save_failed
    JitenSaveOutcome.Failed -> R.string.jiten_save_failed
}
