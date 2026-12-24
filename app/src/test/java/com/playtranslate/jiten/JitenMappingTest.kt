package com.playtranslate.jiten

import com.playtranslate.model.DictionaryEntry
import com.playtranslate.model.Headword
import com.playtranslate.model.HeadwordDisplay
import com.playtranslate.model.headwordDisplay
import com.playtranslate.model.selectHeadword
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JitenMappingTest {
    private fun entry(packId: Long?, vararg heads: Headword, kanaOnly: Boolean = false) = DictionaryEntry(
        slug = "x", packId = packId, isCommon = null, tags = emptyList(),
        jlpt = emptyList(), headwords = heads.toList(), senses = emptyList(),
        isKanaOnly = kanaOnly,
    )

    @Test fun `identity uses displayed writing and selected lemma kana not occurrence reading`() {
        val e = entry(1L, Headword(written = "食べる", reading = "たべる"))
        assertEquals(
            JitenWordIdentity(1, "食べる", "たべる", "食べた"),
            jitenWordIdentity(
                e, HeadwordDisplay(written = "食べる", reading = "たべる"),
                lookupForm = "食べる", readingHint = "たべた", surface = "食べた",
            ),
        )
        val kana = entry(2L, Headword(written = "何故", reading = "なぜ"), kanaOnly = true)
        assertEquals(
            JitenWordIdentity(2, "なぜ", null, "なぜ"),
            jitenWordIdentity(
                kana, HeadwordDisplay(written = "なぜ", reading = null),
                lookupForm = "なぜ", readingHint = null, surface = "なぜ",
            ),
        )
        val noPack = entry(null, Headword(written = "食べる", reading = "たべる"))
        assertNull(
            jitenWordIdentity(
                noPack, HeadwordDisplay(written = "食べる", reading = "たべる"),
                "食べる", "たべる", "食べる",
            ),
        )
    }

    @Test fun `homograph keeps displayed writing requested reading and pack id`() {
        val e = entry(3L,
            Headword(written = "明日", reading = "あした"),
            Headword(written = "明日", reading = "あす"),
        )
        assertEquals(
            JitenWordIdentity(3, "明日", "あす", "明日"),
            jitenWordIdentity(
                e, HeadwordDisplay(written = "明日", reading = "あした"),
                lookupForm = "明日", readingHint = "あす", surface = "明日",
            ),
        )
    }

    @Test fun `displayed row identity follows the displayed reading over a missing hint`() {
        val e = entry(
            3L,
            Headword(written = "明日", reading = "あした"),
            Headword(written = "明日", reading = "あす"),
        )
        val display = e.headwordDisplay(e.selectHeadword("あす", "明日", null), "あす")
        assertEquals(
            JitenWordIdentity(3, "明日", "あす", "あす"),
            jitenDisplayedWordIdentity(
                e, display, lookupForm = "明日", readingHint = null, surface = "あす",
            ),
        )
    }

    @Test fun `status kinds preserve combinations and expose authenticated new`() {
        assertEquals(listOf(JitenStatusKind.NEW), jitenStatusKinds(listOf(0), tracked = false))
        assertEquals(listOf(JitenStatusKind.NEW), jitenStatusKinds(listOf(0), tracked = true))
        assertEquals(listOf(JitenStatusKind.MASTERED), jitenStatusKinds(listOf(5), false))
        assertEquals(listOf(JitenStatusKind.MATURE, JitenStatusKind.SUSPENDED), jitenStatusKinds(listOf(2, 7), false))
        assertEquals(listOf(JitenStatusKind.MASTERED, JitenStatusKind.REDUNDANT), jitenStatusKinds(listOf(5, 6), false))
        assertEquals(listOf(JitenStatusKind.LEARNING, JitenStatusKind.DUE), jitenStatusKinds(listOf(1, 4), false))
        assertEquals(listOf(JitenStatusKind.MATURE, JitenStatusKind.DUE), jitenStatusKinds(listOf(2, 4), false))
        assertEquals(listOf(JitenStatusKind.DUE), jitenStatusKinds(listOf(4), false))
        assertEquals(listOf(JitenStatusKind.BLACKLISTED), jitenStatusKinds(listOf(3), false))
        assertEquals(listOf(JitenStatusKind.SUSPENDED), jitenStatusKinds(listOf(7), false))
        assertEquals(listOf(JitenStatusKind.TRACKED), jitenStatusKinds(null, tracked = true))
        assertEquals(emptyList<JitenStatusKind>(), jitenStatusKinds(null, tracked = false))
    }

    @Test fun `status actions avoid terminal and derived states and unknown codes`() {
        assertEquals(JitenStatusAction.NONE, jitenStatusAction(null))
        assertEquals(JitenStatusAction.MASTER, jitenStatusAction(emptyList()))
        assertEquals(JitenStatusAction.MASTER, jitenStatusAction(listOf(0)))
        assertEquals(JitenStatusAction.MASTER, jitenStatusAction(listOf(1, 4)))
        assertEquals(JitenStatusAction.UNMASTER, jitenStatusAction(listOf(5)))
        assertEquals(JitenStatusAction.NONE, jitenStatusAction(listOf(5, 6)))
        assertEquals(JitenStatusAction.NONE, jitenStatusAction(listOf(3)))
        assertEquals(JitenStatusAction.NONE, jitenStatusAction(listOf(2, 7)))
        assertEquals(JitenStatusAction.NONE, jitenStatusAction(listOf(99)))
        assertEquals(JitenStatusAction.NONE, jitenStatusAction(listOf(0, 99)))
        assertEquals(JitenStatusAction.NONE, jitenStatusAction(listOf(5, 8)))
        assertEquals(JitenStatusAction.NONE, jitenStatusAction(listOf(-1)))
    }

    @Test fun `sentence wraps first target surface and enforces 150 chars`() {
        assertEquals("**食べる**。", formatJitenSentence("食べる。", "食べる"))
        val fits = "あ".repeat(143) + "食べる"
        assertEquals("あ".repeat(143) + "**食べる**", formatJitenSentence(fits, "食べる"))
        assertNull(formatJitenSentence("あ".repeat(144) + "食べる", "食べる"))
        assertNull(formatJitenSentence("飲む。", "食べる"))
        assertNull(formatJitenSentence("  ", "食べる"))
        assertEquals("I **eat** now", formatJitenSentence("I eat now", "eat"))
        assertEquals("**猫** と 猫", formatJitenSentence("**猫** と 猫", "猫"))
        assertEquals("I **eat** now and eat", formatJitenSentence("I eat now and eat", "eat"))
    }

    @Test fun `session toString does not expose api key`() {
        val session = JitenSession(1L, "ak_secret_key", "owner", 42, 3L)
        val text = session.toString()
        assertFalse(text.contains("ak_secret_key"))
    }

    @Test fun `only active static decks are selectable`() {
        val decks = listOf(
            JitenStudyDeck(1, "Media", deckType = 0),
            JitenStudyDeck(2, "Mining", deckType = 2, isActive = true),
            JitenStudyDeck(3, "Smart", deckType = 3),
            JitenStudyDeck(4, "Paused", deckType = 2, isActive = false),
        )
        assertEquals(listOf(2), staticJitenDecks(decks).map { it.userStudyDeckId })
    }

    @Test fun `account owner is a stable non-raw fingerprint`() {
        val a = jitenAccountOwner("ak_secret")
        assertEquals(a, jitenAccountOwner(" ak_secret "))
        assertNotEquals(a, jitenAccountOwner("ak_other"))
        assertFalse(a.contains("ak_secret"))
    }
}
