package com.playtranslate.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.R
import com.playtranslate.jiten.JitenSaveOutcome
import com.playtranslate.jiten.JitenStatusAction
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenStatusUpdate
import com.playtranslate.language.SourceLangId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class JitenUiTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `every status kind maps to a unique string resource including new`() {
        val expected = mapOf(
            JitenStatusKind.NEW to R.string.jiten_status_new,
            JitenStatusKind.MASTERED to R.string.jiten_status_mastered,
            JitenStatusKind.MATURE to R.string.jiten_status_mature,
            JitenStatusKind.LEARNING to R.string.jiten_status_learning,
            JitenStatusKind.DUE to R.string.jiten_status_due,
            JitenStatusKind.BLACKLISTED to R.string.jiten_status_blacklisted,
            JitenStatusKind.SUSPENDED to R.string.jiten_status_suspended,
            JitenStatusKind.REDUNDANT to R.string.jiten_status_redundant,
            JitenStatusKind.TRACKED to R.string.jiten_status_tracked,
        )
        assertEquals(JitenStatusKind.values().toSet(), expected.keys)
        for ((kind, res) in expected) assertEquals(res, jitenStatusRes(kind))
        assertEquals(expected.size, expected.values.toSet().size)
    }

    @Test
    fun `status action resources name master and unmaster`() {
        assertEquals(R.string.jiten_status_action_master, jitenStatusActionRes(JitenStatusAction.MASTER))
        assertEquals(R.string.jiten_status_action_unmaster, jitenStatusActionRes(JitenStatusAction.UNMASTER))
    }

    @Test
    fun `update toast prefers not applied then unavailable read back then requested outcome`() {
        fun update(applied: Boolean, states: List<Int>?, tracked: Boolean = true) =
            JitenStatusUpdate(applied, states, tracked)

        assertEquals(
            R.string.jiten_status_mastered_toast,
            jitenStatusUpdateToastRes(JitenStatusAction.MASTER, update(true, listOf(5))),
        )
        assertEquals(
            R.string.jiten_status_unchanged,
            jitenStatusUpdateToastRes(JitenStatusAction.MASTER, update(true, listOf(1))),
        )
        assertEquals(
            R.string.jiten_status_unmastered_toast,
            jitenStatusUpdateToastRes(JitenStatusAction.UNMASTER, update(true, listOf(1))),
        )
        assertEquals(
            R.string.jiten_status_unchanged,
            jitenStatusUpdateToastRes(JitenStatusAction.UNMASTER, update(true, listOf(5, 6))),
        )
        assertEquals(
            R.string.jiten_status_updated,
            jitenStatusUpdateToastRes(JitenStatusAction.MASTER, update(true, null)),
        )
        assertEquals(
            R.string.jiten_status_changed,
            jitenStatusUpdateToastRes(JitenStatusAction.MASTER, update(false, listOf(3))),
        )
        assertEquals(
            R.string.jiten_status_unchanged,
            jitenStatusUpdateToastRes(JitenStatusAction.NONE, update(true, listOf(5))),
        )
    }

    @Test
    fun `show word action requires configured key a non negative deck and japanese`() {
        assertTrue(showJitenWordAction(true, 0, SourceLangId.JA))
        assertTrue(showJitenWordAction(true, 9, SourceLangId.JA))
        assertFalse(showJitenWordAction(false, 9, SourceLangId.JA))
        assertFalse(showJitenWordAction(true, -1, SourceLangId.JA))
        assertFalse(showJitenWordAction(true, 0, SourceLangId.EN))
        assertFalse(showJitenWordAction(true, 0, SourceLangId.ZH))
        assertFalse(showJitenWordAction(false, -1, SourceLangId.EN))
    }

    @Test
    fun `status text joins labels under the Jiten prefix`() {
        assertEquals(
            "Jiten: Mastered · Suspended",
            jitenStatusText(ctx, listOf(JitenStatusKind.MASTERED, JitenStatusKind.SUSPENDED)),
        )
        assertNull(jitenStatusText(ctx, emptyList()))
    }

    @Test
    fun `save outcome resources follow added precedence and failure mappings`() {
        assertEquals(
            R.string.jiten_saved_word_with_sentence,
            jitenSaveOutcomeRes(JitenSaveOutcome.Added(true, false, false)),
        )
        assertEquals(
            R.string.jiten_saved_sentence_skipped,
            jitenSaveOutcomeRes(JitenSaveOutcome.Added(null, true, false)),
        )
        assertEquals(
            R.string.jiten_saved_sentence_limit,
            jitenSaveOutcomeRes(JitenSaveOutcome.Added(false, false, true)),
        )
        assertEquals(
            R.string.jiten_saved_sentence_not_stored,
            jitenSaveOutcomeRes(JitenSaveOutcome.Added(false, false, false)),
        )
        assertEquals(
            R.string.jiten_saved_word,
            jitenSaveOutcomeRes(JitenSaveOutcome.Added(null, false, false)),
        )
        // Precedence: skipped beats limit and stored; limit beats stored.
        assertEquals(
            R.string.jiten_saved_sentence_skipped,
            jitenSaveOutcomeRes(JitenSaveOutcome.Added(true, true, true)),
        )
        assertEquals(
            R.string.jiten_saved_sentence_limit,
            jitenSaveOutcomeRes(JitenSaveOutcome.Added(true, false, true)),
        )
        assertEquals(
            R.string.jiten_save_no_deck,
            jitenSaveOutcomeRes(JitenSaveOutcome.NoDeck),
        )
        assertEquals(
            R.string.jiten_save_deck_missing,
            jitenSaveOutcomeRes(JitenSaveOutcome.DeckMissing),
        )
        assertEquals(
            R.string.jiten_save_word_not_found,
            jitenSaveOutcomeRes(JitenSaveOutcome.WordNotResolved),
        )
        assertEquals(
            R.string.jiten_save_failed,
            jitenSaveOutcomeRes(JitenSaveOutcome.Failed()),
        )
    }
}
