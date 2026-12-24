package com.playtranslate.ui

import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.view.Display
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.OcrManager
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.TestSecretCodec
import com.playtranslate.jiten.JitenCache
import com.playtranslate.jiten.JitenClient
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenStudyDeck
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.RecordingTransport
import com.playtranslate.jiten.inJiten
import com.playtranslate.language.PreloadResult
import com.playtranslate.language.SourceLangId
import com.playtranslate.language.SourceLanguageEngine
import com.playtranslate.language.SourceLanguageEngines
import com.playtranslate.language.SourceLanguageProfiles
import com.playtranslate.language.TokenSpan
import com.playtranslate.model.DictionaryEntry
import com.playtranslate.model.DictionaryResponse
import com.playtranslate.model.Headword
import com.playtranslate.model.Sense
import com.playtranslate.overlay.OverlayHost
import com.playtranslate.overlay.OwnWindows
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * [DragLookupController]'s compact lens Jiten wiring against a real
 * [JitenRepository] and a recording transport: the always-visible review
 * buttons, the Add icon only for an untracked word with a selected deck,
 * double-tap guards, refresh + box-color callback after review/add, failure
 * toasts, and no state update after an account change.
 */
@RunWith(RobolectricTestRunner::class)
class MagnifierLensJitenControllerTest {

    private class FakeEngine : SourceLanguageEngine {
        override val profile = SourceLanguageProfiles[SourceLangId.JA]
        override suspend fun preload(): PreloadResult = PreloadResult.Success
        override suspend fun tokenize(text: String): List<TokenSpan> = listOf(TokenSpan(text, text))
        override suspend fun lookup(word: String, reading: String?): DictionaryResponse? =
            if (word == "食べる") DictionaryResponse(listOf(EAT)) else null
        override suspend fun memberWordsOf(
            headword: String,
            expressionClass: Boolean,
            headwordReading: String?,
        ): List<TokenSpan> = emptyList()
        override fun close() {}
    }

    private class MultiReadingKanaEngine(
        private val entry: DictionaryEntry,
    ) : SourceLanguageEngine {
        override val profile = SourceLanguageProfiles[SourceLangId.JA]
        override suspend fun preload(): PreloadResult = PreloadResult.Success
        override suspend fun tokenize(text: String): List<TokenSpan> = listOf(TokenSpan(text, text))
        override suspend fun lookup(word: String, reading: String?): DictionaryResponse? =
            if (word == "明日") DictionaryResponse(listOf(entry)) else null
        override suspend fun memberWordsOf(
            headword: String,
            expressionClass: Boolean,
            headwordReading: String?,
        ): List<TokenSpan> = emptyList()
        override fun close() {}
    }

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dir: File
    private lateinit var prefs: Prefs
    private val transport = RecordingTransport()
    private lateinit var repo: JitenRepository
    private lateinit var host: OverlayHost
    private lateinit var lens: MagnifierLens
    private lateinit var controller: DragLookupController
    private val stateChanges = mutableListOf<Pair<String, List<JitenStatusKind>>>()
    private val identityStateChanges = mutableListOf<JitenWordIdentity>()

    @Suppress("UNCHECKED_CAST")
    private val engines: ConcurrentHashMap<SourceLangId, SourceLanguageEngine>
        get() = ReflectionHelpers.getStaticField(SourceLanguageEngines::class.java, "cache")

    private fun sp() = ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        sp().edit().clear().commit()
        DefinitionShells.reset()
        ShadowToast.reset()
        stateChanges.clear()
        identityStateChanges.clear()
        dir = Files.createTempDirectory("lens-jiten").toFile()
        prefs = Prefs(ctx, TestSecretCodec())
        prefs.sourceLang = "ja"
        prefs.setTarget("en")
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining", true))
        val cache = JitenCache(File(dir, "cache.json"))
        repo = JitenRepository(prefs, JitenClient(transport), cache)
        engines[SourceLangId.JA] = FakeEngine()
        host = OverlayHost(ctx, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        val wm = OwnWindows.manager(ctx)!!
        lens = MagnifierLens(ctx, wm, Display.DEFAULT_DISPLAY, host)
        controller = DragLookupController(
            context = ctx,
            displayId = Display.DEFAULT_DISPLAY,
            popup = WordLookupPopup(ctx, wm, Display.DEFAULT_DISPLAY, host),
            magnifier = lens,
            overlayHost = host,
            jitenRepositoryOverride = repo,
            prefsOverride = prefs,
        )
        controller.onJitenStateChanged = { identity, kinds, _ ->
            stateChanges += identity.surface to kinds
            identityStateChanges += identity
        }
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
        if (::lens.isInitialized) lens.dismiss()
        if (::host.isInitialized) host.removeAll()
        shadowOf(Looper.getMainLooper()).idle()
        ShadowToast.reset()
        SourceLanguageEngines.release(SourceLangId.JA)
        sp().edit().clear().commit()
        if (::dir.isInitialized) dir.deleteRecursively()
        DefinitionShells.reset()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settle() {
        repeat(20) {
            idle()
            Thread.sleep(5)
        }
    }

    private fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            idle()
            if (done()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    private fun resolvedBody(
        wordId: Int = 3,
        word: String = "食べる",
        reading: String = "たべる",
        readingIndex: Int = 0,
    ) = """{"resolved":[{"word":"$word","reading":"$reading","wordId":$wordId,"readingIndex":$readingIndex}]}"""

    private fun lookupBody(vararg states: Int, decks: List<Int> = emptyList()) =
        com.playtranslate.jiten.jitenLookupBody(states.toList(), decks)

    private fun activeDeckBody(deckId: Int = 9) =
        """[{"userStudyDeckId":$deckId,"name":"Mining","deckType":2,"isActive":true}]"""

    private fun startWordLookup() {
        val line = OcrManager.OcrLine(text = "食べる", bounds = Rect(0, 0, 100, 30))
        controller.lookUpWord(
            lines = listOf(line),
            at = DragLookupController.TokenAt(
                line,
                TokenSpan("食べる", "食べる", "たべる"),
                charOffset = 0,
                surface = "食べる",
            ),
            anchor = Rect(0, 0, 100, 30),
            fromController = false,
        )
        awaitUntil("the lens shows its word row") {
            lens.shownRowsForTest().filterIsInstance<DefRow.Word>().any { it.data.word == "食べる" }
        }
    }

    private fun jitenRow(): DefRow.Word =
        lens.shownRowsForTest().filterIsInstance<DefRow.Word>().first { it.data.word == "食べる" }

    private fun currentControls(addable: Boolean, reviewable: Boolean = true): JitenControls =
        JitenControls(
            addable = addable,
            reviewable = reviewable,
            accountGeneration = repo.currentAccountGeneration(),
            deckRevision = if (addable) repo.currentDeckRevision() else null,
        )

    private fun awaitControls(addable: Boolean, reviewable: Boolean = true) {
        val expected = currentControls(addable, reviewable)
        awaitUntil("lens controls $expected") { jitenRow().jiten == expected }
    }

    private fun addAction(): String = requireNotNull(jitenRow().jiten?.jitenAddAction())
    private fun againAction(): String = requireNotNull(jitenRow().jiten?.jitenAgainAction())
    private fun hardAction(): String = requireNotNull(jitenRow().jiten?.jitenHardAction())
    private fun goodAction(): String = requireNotNull(jitenRow().jiten?.jitenGoodAction())
    private fun easyAction(): String = requireNotNull(jitenRow().jiten?.jitenEasyAction())

    @Test
    fun `review buttons stay and add hides once the word is in Jiten, with a refresh and box recolors`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, "{}")
        transport.respond(200, lookupBody(1))
        startWordLookup()
        awaitControls(addable = true)

        lens.tapRowForTest(jitenRow().id, againAction())

        awaitUntil("review success toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_reviewed_again_toast)
        }
        val review = transport.calls.single { it.url.endsWith("/srs/review") }
        assertEquals("POST", review.method)
        val body = review.body!!
        assertTrue(body, body.contains("\"wordId\":3"))
        assertTrue(body, body.contains("\"readingIndex\":0"))
        assertTrue(body, body.contains("\"rating\":1"))
        assertTrue(body, Regex("\"clientRequestId\":\"[0-9a-f-]{36}\"").containsMatchIn(body))

        awaitControls(addable = false)
        assertEquals(
            listOf("食べる" to listOf(JitenStatusKind.LEARNING)),
            stateChanges,
        )
        assertEquals(4, transport.calls.size)
    }

    @Test
    fun `a kana-only multi-reading token's box identity matches the DragLookupController row identity`() {
        val kanaMulti = DictionaryEntry(
            slug = "明日",
            packId = 33L,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(
                Headword("明日", "あした"),
                Headword("明日", "あす"),
            ),
            senses = emptyList(),
            isKanaOnly = true,
        )
        engines[SourceLangId.JA] = MultiReadingKanaEngine(kanaMulti)
        val token = TokenSpan(surface = "あす", lookupForm = "明日", reading = "あす")
        val line = OcrManager.OcrLine(text = "あす", bounds = Rect(0, 0, 100, 30))

        // The box highlighter's identity for this token.
        val boxTransport = RecordingTransport()
        val boxRepo = JitenRepository(
            prefs, JitenClient(boxTransport), JitenCache(File(dir, "box-cache.json")),
        )
        val highlighter = JitenOverlayHighlighter(ctx, prefs, boxRepo)
        boxTransport.respond(200, resolvedBody(wordId = 33, word = "あす", reading = "", readingIndex = 0))
        boxTransport.respond(200, com.playtranslate.jiten.jitenLookupBatchBody(listOf(listOf(0))))
        val boxIdentity = runBlocking {
            highlighter.highlights(SourceLangId.JA, listOf(line), listOf(listOf(token)))
        }.identitiesBySlot[0 to 0]
        val expected = JitenWordIdentity(33, "あす", null, "あす")
        assertEquals("box identity selects the token's hinted reading", expected, boxIdentity)

        // The DragLookupController's lens row identity through the real
        // lookUpWord -> PopupData -> Jiten controls path.
        transport.respond(200, resolvedBody(wordId = 33, word = "あす", reading = "", readingIndex = 0))
        transport.respond(200, lookupBody(0))
        controller.lookUpWord(
            lines = listOf(line),
            at = DragLookupController.TokenAt(
                line,
                token,
                charOffset = 0,
                surface = "あす",
            ),
            anchor = Rect(0, 0, 100, 30),
            fromController = false,
        )
        awaitUntil("the kana row shows in the lens") {
            lens.shownRowsForTest().filterIsInstance<DefRow.Word>().any { it.data.word == "あす" }
        }
        fun kanaRow(): DefRow.Word =
            lens.shownRowsForTest().filterIsInstance<DefRow.Word>()
                .first { it.data.word == "あす" }
        awaitUntil("the lens row's Jiten controls load") {
            kanaRow().jiten?.addable == true
        }
        transport.respond(200, "{}")
        transport.respond(200, lookupBody(5))
        val row = kanaRow()
        lens.tapRowForTest(row.id, requireNotNull(row.jiten?.jitenGoodAction()))
        awaitUntil("the lens row emits its reviewed identity") {
            identityStateChanges.isNotEmpty()
        }
        assertEquals(
            "box identity equals its visible lens row identity",
            boxIdentity,
            identityStateChanges.single(),
        )
    }

    @Test
    fun `a delayed status republish keeps a scrolled single-section lens at its offset`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respondDelayed(200, lookupBody(0), gate) { entered.complete(Unit) }
        startWordLookup()
        awaitUntil("delayed status load in flight") { entered.isCompleted }
        awaitUntil("bottom controls rendered while status loads") { jitenRow().jiten?.reviewable == true }
        lens.layoutRowsForTest(3000)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        lens.scrollToForTest(320)
        assertEquals("precondition: the single section is scrolled", 320, lens.scrollYForTest())

        gate.complete(Unit)
        awaitControls(addable = true)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))

        assertEquals(
            "a Jiten controls republish must not jump a scrolled single-section lens to the top",
            320,
            lens.scrollYForTest(),
        )
    }

    @Test
    fun `hard and easy review buttons send grades 2 and 4 with their toasts`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(2))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(4))
        startWordLookup()
        awaitControls(addable = true)

        lens.tapRowForTest(jitenRow().id, hardAction())
        awaitUntil("hard review toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_reviewed_hard_toast)
        }
        val hardReview = transport.calls.single { it.url.endsWith("/srs/review") }
        val hardBody = hardReview.body!!
        assertTrue(hardBody, hardBody.contains("\"wordId\":3"))
        assertTrue(hardBody, hardBody.contains("\"readingIndex\":0"))
        assertTrue(hardBody, hardBody.contains("\"rating\":2"))

        ShadowToast.reset()
        lens.tapRowForTest(jitenRow().id, easyAction())
        awaitUntil("easy review toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_reviewed_easy_toast)
        }
        val easyReview = transport.calls.last { it.url.endsWith("/srs/review") }
        val easyBody = easyReview.body!!
        assertTrue(easyBody, easyBody.contains("\"rating\":4"))
        assertEquals(2, transport.calls.count { it.url.endsWith("/srs/review") })
    }

    @Test
    fun `two-button setting renders only Again and Good and rejects Hard and Easy`() {
        prefs.jitenUseTwoGrades = true
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        val expected = currentControls(addable = true).copy(twoGrades = true)
        awaitUntil("two-button controls with Add visible") {
            val controls = jitenRow().jiten
            controls == expected &&
                controls.jitenAgainAction() != null &&
                controls.jitenGoodAction() != null &&
                controls.jitenHardAction() == null &&
                controls.jitenEasyAction() == null
        }
        assertEquals(expected, jitenRow().jiten)
        val reviewsBefore = transport.calls.count { it.url.endsWith("/srs/review") }
        val boundHard = DefAction.jitenHard(repo.currentAccountGeneration())
        val boundEasy = DefAction.jitenEasy(repo.currentAccountGeneration())
        lens.tapRowForTest(jitenRow().id, boundHard)
        lens.tapRowForTest(jitenRow().id, boundEasy)
        idle()
        assertEquals(reviewsBefore, transport.calls.count { it.url.endsWith("/srs/review") })
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a double tap on review sends one review`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respondDelayed(200, "{}", gate) { entered.complete(Unit) }
        transport.respond(200, lookupBody(5))
        startWordLookup()
        awaitControls(addable = true)

        val id = jitenRow().id
        lens.tapRowForTest(id, goodAction())
        awaitUntil("review in flight") { entered.isCompleted }
        lens.tapRowForTest(id, goodAction())
        idle()
        assertEquals(1, transport.calls.count { it.url.endsWith("/srs/review") })

        gate.complete(Unit)
        awaitUntil("review success toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_reviewed_good_toast)
        }
        awaitControls(addable = false)
        assertEquals(1, transport.calls.count { it.url.endsWith("/srs/review") })
        assertEquals(
            listOf("食べる" to listOf(JitenStatusKind.MASTERED)),
            stateChanges,
        )
    }

    @Test
    fun `review failure reports a failure toast and keeps the controls`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(500, """{"error":"do not show"}""")
        startWordLookup()
        awaitControls(addable = true)

        lens.tapRowForTest(jitenRow().id, againAction())

        awaitUntil("review failure toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_review_failed)
        }
        assertEquals(currentControls(addable = true), jitenRow().jiten)
        assertTrue("a failed review recolors nothing", stateChanges.isEmpty())
    }

    @Test
    fun `add sends the word with its sentence, guards double taps, and refreshes the row`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(200, """{"success":true,"sentenceStored":true}""", gate) {
            entered.complete(Unit)
        }
        transport.respond(200, lookupBody(5))
        startWordLookup()
        awaitControls(addable = true)

        val id = jitenRow().id
        lens.tapRowForTest(id, addAction())
        awaitUntil("add in flight") { entered.isCompleted }
        lens.tapRowForTest(id, addAction())
        idle()
        assertEquals(1, transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") })

        gate.complete(Unit)
        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_saved_word_with_sentence)
        }
        val add = transport.calls.single { it.url.endsWith("/srs/study-decks/9/words") }
        assertEquals("POST", add.method)
        val body = add.body!!
        assertTrue(body, body.contains("\"wordId\":3"))
        assertTrue(body, body.contains("\"readingIndex\":0"))
        assertTrue(body, body.contains("\"sentence\":\"**食べる**\""))
        assertTrue(body, body.contains("\"source\":\"PlayTranslate\""))
        awaitControls(addable = false)
        assertEquals(listOf("食べる" to listOf(JitenStatusKind.MASTERED)), stateChanges)
        assertEquals(7, transport.calls.size)
    }

    @Test
    fun `inactive deck discovered at save time refuses Add and refreshes flag`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(
            200,
            """[{"userStudyDeckId":9,"name":"Mining","deckType":2,"isActive":false}]""",
        )
        startWordLookup()
        awaitControls(addable = true)
        val add = addAction()
        ShadowToast.reset()

        lens.tapRowForTest(jitenRow().id, add)

        awaitUntil("deck missing toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_save_deck_missing)
        }
        awaitControls(addable = false)
        assertFalse(prefs.jitenDeckIsActive)
        assertNull(jitenRow().jiten?.jitenAddAction())
        assertEquals(
            0,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
    }

    @Test
    fun `post-add static deck membership hides Add and blocks a repeat`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respond(200, """{"success":true,"sentenceStored":true}""")
        transport.respond(200, lookupBody(0, decks = listOf(9)))
        startWordLookup()
        awaitControls(addable = true)
        val id = jitenRow().id
        val add = addAction()

        lens.tapRowForTest(id, add)
        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_saved_word_with_sentence)
        }
        awaitControls(addable = false)
        assertEquals(listOf("食べる" to listOf(JitenStatusKind.NEW)), stateChanges)

        val addCalls = transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") }
        assertEquals(1, addCalls)
        lens.tapRowForTest(id, add)
        repeat(5) {
            idle()
            Thread.sleep(5)
        }
        assertEquals(addCalls, transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") })
        assertTrue(
            "a static-deck member has no Add action to tap",
            jitenRow().jiten == currentControls(addable = false),
        )
    }

    @Test
    fun `fresh membership check rejects Add when static deck membership exists`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0, decks = listOf(9)))
        startWordLookup()
        awaitControls(addable = true)
        val add = addAction()

        lens.tapRowForTest(jitenRow().id, add)

        awaitUntil("rejected add toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_save_failed)
        }
        awaitControls(addable = false)
        assertEquals(
            0,
            transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") },
        )
        assertEquals(
            2,
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") },
        )
    }

    @Test
    fun `word already in destination deck hides Add without POST or saved toast`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, """[{"wordId":3,"readingIndex":0}]""")
        startWordLookup()
        awaitControls(addable = true)
        ShadowToast.reset()

        lens.tapRowForTest(jitenRow().id, addAction())

        awaitControls(addable = false)
        awaitUntil("already-in-deck emits the identity state") { stateChanges.isNotEmpty() }
        assertEquals(
            listOf("食べる" to listOf(JitenStatusKind.NEW)),
            stateChanges,
        )
        assertNull(ShadowToast.getTextOfLatestToast())
        assertEquals(
            0,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks") })
    }

    @Test
    fun `word keys preflight failure keeps Add eligible and sends no POST`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(503, """{}""")
        startWordLookup()
        awaitControls(addable = true)
        ShadowToast.reset()

        lens.tapRowForTest(jitenRow().id, addAction())

        awaitUntil("preflight failure toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_save_failed)
        }
        awaitControls(addable = true)
        assertEquals(
            0,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks") })
    }

    @Test
    fun `inactive selected deck hides Add and sends no POST`() {
        prefs.jitenDeckIsActive = false
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = false)
        assertNull(jitenRow().jiten?.jitenAddAction())
        repeat(5) {
            idle()
            Thread.sleep(5)
        }
        assertEquals(
            0,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
    }

    @Test
    fun `inactive destination after rendered Add refuses dispatch`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        val add = addAction()
        prefs.jitenDeckIsActive = false

        lens.tapRowForTest(jitenRow().id, add)
        repeat(10) {
            idle()
            Thread.sleep(5)
        }

        assertEquals(
            0,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
    }

    @Test
    fun `an account change during a review does not update status or show success`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respondDelayed(200, "{}", gate) { entered.complete(Unit) }
        startWordLookup()
        awaitControls(addable = true)

        lens.tapRowForTest(jitenRow().id, goodAction())
        awaitUntil("review in flight") { entered.isCompleted }
        runBlocking { repo.disconnect().getOrThrow() }
        awaitUntil("account change clears the lens controls") {
            jitenRow().jiten == null
        }

        gate.complete(Unit)
        awaitUntil("stale review reports failure") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_review_failed)
        }
        assertTrue("the old review never recolors a box", stateChanges.isEmpty())
        assertNull("the old review never restores controls", jitenRow().jiten)
        assertTrue(ShadowToast.getTextOfLatestToast() != ctx.getString(R.string.jiten_reviewed_good_toast))
    }

    @Test
    fun `an account change during an add shows the save failure toast and updates nothing`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(200, """{"success":true}""", gate) { entered.complete(Unit) }
        startWordLookup()
        awaitControls(addable = true)

        lens.tapRowForTest(jitenRow().id, addAction())
        awaitUntil("add in flight") { entered.isCompleted }
        runBlocking { repo.disconnect().getOrThrow() }
        awaitUntil("account change clears the lens controls") { jitenRow().jiten == null }

        gate.complete(Unit)
        awaitUntil("stale add reports failure") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_save_failed)
        }
        assertTrue(stateChanges.isEmpty())
        assertNull(jitenRow().jiten)
        assertEquals(
            2,
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") },
        )
    }

    @Test
    fun `non-authoritative status leaves the add button hidden`() {
        transport.respond(200, resolvedBody())
        transport.respond(500, """{"error":"unavailable"}""")
        startWordLookup()
        awaitUntil("non-authoritative status load answered") {
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") } == 1
        }
        settle()

        val controls = jitenRow().jiten
        assertEquals(currentControls(addable = false), controls)
        assertNull("fallback has no Add action", jitenRow().jiten?.jitenAddAction())
    }

    @Test
    fun `add forces a fresh authoritative membership check before writing`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        val add = addAction()
        // Membership changed on Jiten after the lens cached New: the Add tap
        // must re-read it instead of trusting the cached absent snapshot.
        transport.respond(200, lookupBody(5))
        ShadowToast.reset()
        val addCalls = transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") }

        lens.tapRowForTest(jitenRow().id, add)

        awaitUntil("rejected add toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_save_failed)
        }
        awaitControls(addable = false)
        assertEquals(
            addCalls,
            transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") },
        )
        assertEquals(
            2,
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") },
        )
    }

    @Test
    fun `a failed initial status read retries on the next lookup`() {
        transport.respond(200, resolvedBody())
        transport.respond(500, """{"error":"unavailable"}""")
        startWordLookup()
        awaitUntil("initial failed status load answered") {
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") } == 1
        }
        settle()
        awaitControls(addable = false)

        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        assertEquals(
            2,
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") },
        )
    }

    @Test
    fun `a fresh failed status lookup hides Add then retries on the next lookup`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        val add = addAction()
        transport.respond(500, """{"error":"unavailable"}""")
        ShadowToast.reset()

        lens.tapRowForTest(jitenRow().id, add)

        awaitUntil("failed fresh check toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_save_failed)
        }
        awaitControls(addable = false)
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") })

        // The transient failure is not cached as loaded: reopening/looking up
        // schedules the status read again and Add returns when Jiten recovers.
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        assertEquals(
            3,
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") },
        )
    }

    @Test
    fun `add carries the sentence captured at tap time`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(200, """{"success":true,"sentenceStored":true}""", gate) {
            entered.complete(Unit)
        }
        transport.respond(200, lookupBody(5))
        startWordLookup()
        awaitControls(addable = true)

        lens.tapRowForTest(jitenRow().id, addAction())
        // The coroutine has not run yet: changing the live sentence must not
        // change the one the tapped action sends.
        controller.javaClass.getDeclaredField("currentSentence")
            .apply { isAccessible = true }.set(controller, null)
        awaitUntil("add in flight") { entered.isCompleted }
        gate.complete(Unit)
        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_saved_word_with_sentence)
        }
        val add = transport.calls.single { it.url.endsWith("/srs/study-decks/9/words") }
        val body = add.body!!
        assertTrue(body, body.contains("\"sentence\":\"**食べる**\""))
    }

    @Test
    fun `a deck switch during a gated Add preserves success and hides Add after refresh`() {
        val addGate = CompletableDeferred<Unit>()
        val addEntered = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(200, """{"success":true,"sentenceStored":true}""", addGate) {
            addEntered.complete(Unit)
        }
        transport.respond(200, lookupBody(5))
        startWordLookup()
        awaitControls(addable = true)

        lens.tapRowForTest(jitenRow().id, addAction())
        awaitUntil("add in flight") { addEntered.isCompleted }
        val session = runBlocking { repo.session()!! }
        assertTrue(runBlocking { repo.selectDeck(session, JitenStudyDeck(11, "Other", 2)) })
        addGate.complete(Unit)

        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_saved_word_with_sentence)
        }
        awaitControls(addable = false)
        assertEquals(listOf("食べる" to listOf(JitenStatusKind.MASTERED)), stateChanges)
        repeat(5) {
            idle()
            Thread.sleep(5)
        }
        assertEquals(
            "a deck switch during a gated Add must not turn success into failure",
            ctx.getString(R.string.jiten_saved_word_with_sentence),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `a deck switch during the post-add refresh still commits and hides Add`() {
        val refreshGate = CompletableDeferred<Unit>()
        val refreshEntered = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respond(200, """{"success":true,"sentenceStored":true}""")
        transport.respondDelayed(200, lookupBody(5), refreshGate) {
            refreshEntered.complete(Unit)
        }
        startWordLookup()
        awaitControls(addable = true)

        lens.tapRowForTest(jitenRow().id, addAction())
        awaitUntil("post-add refresh in flight") { refreshEntered.isCompleted }
        val session = runBlocking { repo.session()!! }
        assertTrue(runBlocking { repo.selectDeck(session, JitenStudyDeck(11, "Other", 2)) })
        refreshGate.complete(Unit)

        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_saved_word_with_sentence)
        }
        awaitControls(addable = false)
        assertEquals(listOf("食べる" to listOf(JitenStatusKind.MASTERED)), stateChanges)
        repeat(5) {
            idle()
            Thread.sleep(5)
        }
        assertEquals(
            "a deck switch must not turn the accepted Add into a failure toast",
            ctx.getString(R.string.jiten_saved_word_with_sentence),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `a deck switch after validation cannot rebind the rendered Add`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        val staleAdd = addAction()
        ShadowToast.reset()
        val original = requireNotNull(lens.onJitenAddWithBinding)
        lens.onJitenAddWithBinding = { secondary, binding ->
            val session = runBlocking { repo.session()!! }
            assertTrue(runBlocking { repo.selectDeck(session, JitenStudyDeck(11, "Other", 2)) })
            original(secondary, binding)
        }

        lens.tapRowForTest(jitenRow().id, staleAdd)

        awaitUntil("stale bound add fails") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_save_failed)
        }
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks/11/words") })
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") })
    }

    @Test
    fun `an account switch after validation cannot rebind the rendered review`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        val staleReview = goodAction()
        ShadowToast.reset()
        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        val original = requireNotNull(lens.onJitenReviewWithBinding)
        lens.onJitenReviewWithBinding = { secondary, rating, binding ->
            runBlocking {
                repo.connect("ak_B").getOrThrow()
                val session = repo.session()!!
                assertTrue(repo.selectDeck(session, JitenStudyDeck(12, "Second", 2)))
            }
            original(secondary, rating, binding)
        }

        lens.tapRowForTest(jitenRow().id, staleReview)

        awaitUntil("stale bound review fails") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_review_failed)
        }
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/review") })
    }

    @Test
    fun `a queued review action from a previous account is rejected before dispatch`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        val staleReview = goodAction()
        ShadowToast.reset()
        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        assertEquals(1L, repo.currentAccountGeneration())
        val reviewCalls = transport.calls.count { it.url.endsWith("/srs/review") }

        // Before the observer repaints the rows, the live binding already
        // rejects the old account's queued action.
        lens.tapRowForTest(jitenRow().id, staleReview)
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        awaitControls(addable = false)
        repeat(5) {
            idle()
            Thread.sleep(5)
        }

        assertEquals(reviewCalls, transport.calls.count { it.url.endsWith("/srs/review") })
        assertNull(ShadowToast.getTextOfLatestToast())
        assertTrue(staleReview != goodAction())
    }

    @Test
    fun `a queued add action from a previous deck is rejected before dispatch`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startWordLookup()
        awaitControls(addable = true)
        val staleAdd = addAction()
        ShadowToast.reset()
        val session = runBlocking { repo.session()!! }
        assertTrue(runBlocking { repo.selectDeck(session, JitenStudyDeck(11, "Other", 2)) })
        val addCalls = transport.calls.count {
            it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
        }

        // Before the observer repaints, the live deck revision rejects it.
        lens.tapRowForTest(jitenRow().id, staleAdd)
        awaitControls(addable = true)
        // After the repaint, the rendered action's binding rejects it too.
        lens.tapRowForTest(jitenRow().id, staleAdd)
        repeat(5) {
            idle()
            Thread.sleep(5)
        }

        assertEquals(
            addCalls,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
        assertNull(ShadowToast.getTextOfLatestToast())
        assertTrue(staleAdd != addAction())
    }

    private companion object {
        val EAT = DictionaryEntry(
            slug = "食べる",
            packId = 3L,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(Headword("食べる", "たべる")),
            senses = listOf(
                Sense(listOf("to eat"), listOf("verb"), emptyList(), emptyList(), emptyList()),
            ),
        )
    }
}
