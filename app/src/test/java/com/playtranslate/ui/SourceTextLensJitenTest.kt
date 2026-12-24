package com.playtranslate.ui

import android.app.Activity
import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.view.Display
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.TestSecretCodec
import com.playtranslate.jiten.JitenCache
import com.playtranslate.jiten.JitenClient
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenReviewRating
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenStudyDeck
import com.playtranslate.jiten.RecordingTransport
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * The bottom/in-app source-text lens ([SourceTextLens]) and its shared
 * [JitenLensController]: the same always-visible review grades (four, or
 * Again / Good in two-point mode) and authoritative-absence Add icon as the
 * drag lens, with tap-time sentence capture, binding guards, double-tap and
 * account-rotation safety, failure toasts, and the post-review/add source
 * color callback.
 */
@RunWith(RobolectricTestRunner::class)
class SourceTextLensJitenTest {

    class Host : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_PlayTranslate)
            super.onCreate(savedInstanceState)
        }
    }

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

    private class FakeText(
        var value: String,
        private val rect: Rect = Rect(100, 400, 260, 440),
    ) : SourceTextLens.Text {
        override fun displayed(): String = value
        override fun wordRect(span: IntRange, out: Rect): Boolean {
            out.set(rect)
            return true
        }
        override fun setHighlight(span: IntRange?) = Unit
    }

    private val app: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dir: File
    private lateinit var prefs: Prefs
    private val transport = RecordingTransport()
    private lateinit var repo: JitenRepository
    private lateinit var activityController: ActivityController<Host>
    private lateinit var activity: Host
    private lateinit var scope: CoroutineScope
    private lateinit var text: FakeText
    private lateinit var lens: SourceTextLens
    private val stateChanges = mutableListOf<Pair<String, List<JitenStatusKind>>>()

    @Suppress("UNCHECKED_CAST")
    private val engines: ConcurrentHashMap<SourceLangId, SourceLanguageEngine>
        get() = ReflectionHelpers.getStaticField(SourceLanguageEngines::class.java, "cache")

    private fun sp() = app.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        sp().edit().clear().commit()
        DefinitionShells.reset()
        ShadowToast.reset()
        SourceLanguageEngines.release(SourceLangId.JA)
        stateChanges.clear()
        dir = Files.createTempDirectory("source-lens-jiten").toFile()
        prefs = Prefs(app, TestSecretCodec())
        prefs.sourceLang = "ja"
        prefs.setTarget("en")
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining", true))
        val cache = JitenCache(File(dir, "cache.json"))
        repo = JitenRepository(prefs, JitenClient(transport), cache)
        engines[SourceLangId.JA] = FakeEngine()
        activityController = Robolectric.buildActivity(Host::class.java).setup()
        activity = activityController.get()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        text = FakeText("猫が食べる。")
        lens = SourceTextLens(
            ctx = activity,
            wm = activity.windowManager,
            displayId = Display.DEFAULT_DISPLAY,
            overlayHost = null,
            scope = scope,
            ttsAlertTarget = TtsAlertTarget.InActivity(activity),
            text = text,
            screenSize = {
                Point(
                    activity.resources.displayMetrics.widthPixels,
                    activity.resources.displayMetrics.heightPixels,
                )
            },
            opensWithoutEntry = true,
            onAskNeedsLlm = {},
            wireActions = { _, _ -> },
            prefs = prefs,
            jitenRepository = repo,
        )
        lens.wordSpans = listOf(
            SourceWordLookup.TapSpan(
                range = 2..4,
                lookupForm = "食べる",
                reading = "たべる",
                token = TokenSpan(surface = "食べる", lookupForm = "食べる", reading = "たべる"),
            ),
        )
        lens.onJitenStateChanged = { identity, kinds, _ ->
            stateChanges += identity.surface to kinds
        }
    }

    @After
    fun tearDown() {
        if (::lens.isInitialized) lens.dismiss()
        if (::scope.isInitialized) scope.cancel()
        if (::activityController.isInitialized) activityController.pause().stop().destroy()
        SourceLanguageEngines.release(SourceLangId.JA)
        shadowOf(Looper.getMainLooper()).idle()
        ShadowToast.reset()
        sp().edit().clear().commit()
        if (::dir.isInitialized) dir.deleteRecursively()
        DefinitionShells.reset()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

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

    private fun showingLens(): MagnifierLens? =
        SourceTextLens::class.java.getDeclaredField("lens").apply { isAccessible = true }
            .get(lens) as MagnifierLens?

    private fun jitenRow(): DefRow.Word =
        requireNotNull(showingLens()).shownRowsForTest().filterIsInstance<DefRow.Word>()
            .first { it.data.word == "食べる" }

    private fun currentControls(addable: Boolean): JitenControls =
        JitenControls(
            addable = addable,
            reviewable = true,
            accountGeneration = repo.currentAccountGeneration(),
            deckRevision = if (addable) repo.currentDeckRevision() else null,
        )

    private fun awaitControls(addable: Boolean) {
        val expected = currentControls(addable)
        awaitUntil("bottom lens controls $expected") { jitenRow().jiten == expected }
    }

    private fun startLens() {
        lens.onTapAtOffset(2)
        awaitUntil("the bottom lens shows its word row") {
            lens.isShowing && showingLens()?.shownRowsForTest()
                ?.filterIsInstance<DefRow.Word>()
                ?.any { it.data.word == "食べる" } == true
        }
    }

    private fun addAction(): String = requireNotNull(jitenRow().jiten?.jitenAddAction())
    private fun againAction(): String = requireNotNull(jitenRow().jiten?.jitenAgainAction())
    private fun hardAction(): String = requireNotNull(jitenRow().jiten?.jitenHardAction())
    private fun goodAction(): String = requireNotNull(jitenRow().jiten?.jitenGoodAction())
    private fun easyAction(): String = requireNotNull(jitenRow().jiten?.jitenEasyAction())

    @Test
    fun `already-in-Jiten word keeps four review grades, hides Add, and a review refreshes the source color`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(5))
        transport.respond(200, "{}")
        transport.respond(200, lookupBody(1))
        startLens()
        awaitControls(addable = false)

        assertNull("Add is hidden for a word already in Jiten", jitenRow().jiten?.jitenAddAction())
        assertNotNull(againAction())
        assertNotNull(hardAction())
        assertNotNull(goodAction())
        assertNotNull(easyAction())
        assertEquals(currentControls(addable = false), jitenRow().jiten)

        showingLens()!!.tapRowForTest(jitenRow().id, goodAction())
        awaitUntil("review success toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.jiten_reviewed_good_toast)
        }
        val review = transport.calls.single { it.url.endsWith("/srs/review") }
        assertEquals("POST", review.method)
        val body = review.body!!
        assertTrue(body, body.contains("\"wordId\":3"))
        assertTrue(body, body.contains("\"rating\":3"))
        awaitUntil("source color callback") { stateChanges.isNotEmpty() }
        assertEquals(listOf("食べる" to listOf(JitenStatusKind.LEARNING)), stateChanges)
        assertTrue("review keeps the bottom lens up", lens.isShowing)
    }

    @Test
    fun `a delayed Add status keeps a scrolled single-section lens at its offset`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respondDelayed(200, lookupBody(0), gate) { entered.complete(Unit) }
        startLens()
        awaitUntil("delayed status load in flight") { entered.isCompleted }
        awaitUntil("bottom controls rendered while status loads") {
            jitenRow().jiten?.reviewable == true
        }
        val lens = showingLens()!!
        lens.layoutRowsForTest(3000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        lens.scrollToForTest(320)
        assertEquals("precondition: the single section is scrolled", 320, lens.scrollYForTest())

        gate.complete(Unit)
        awaitControls(addable = true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))

        assertEquals(
            "a Jiten controls change must not jump a scrolled single-section lens to the top",
            320,
            lens.scrollYForTest(),
        )
    }

    @Test
    fun `primary action uses the row's resolved reading when the token reading differs`() {
        lens.wordSpans = listOf(
            SourceWordLookup.TapSpan(
                range = 2..4,
                lookupForm = "食べる",
                reading = "たべる",
                token = TokenSpan(surface = "食べる", lookupForm = "食べる", reading = "たべた"),
            ),
        )
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, "{}")
        transport.respond(200, lookupBody(1))
        startLens()
        awaitControls(addable = true)

        val resolveCall = transport.calls.first {
            it.url.endsWith("/user/vocabulary/resolve-words")
        }
        val resolveBody = requireNotNull(resolveCall.body)
        assertTrue(resolveBody, resolveBody.contains("\"reading\":\"たべる\""))
        assertFalse("the tokenizer hint must not override the row identity", resolveBody.contains("たべた"))

        showingLens()!!.tapRowForTest(jitenRow().id, goodAction())
        awaitUntil("review success toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.jiten_reviewed_good_toast)
        }
        val review = transport.calls.single { it.url.endsWith("/srs/review") }
        val reviewBody = requireNotNull(review.body)
        assertTrue(reviewBody, reviewBody.contains("\"wordId\":3"))
        assertTrue(reviewBody, reviewBody.contains("\"readingIndex\":0"))
        awaitUntil("source color callback") { stateChanges.isNotEmpty() }
        assertEquals(listOf("食べる" to listOf(JitenStatusKind.LEARNING)), stateChanges)
    }

    @Test
    fun `release stops the shared Jiten account and deck observers`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startLens()
        awaitControls(addable = true)
        val controller = SourceTextLens::class.java.getDeclaredField("jiten")
            .apply { isAccessible = true }.get(lens)
        fun job(name: String): Job? = controller.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(controller) as? Job
        val accountJob = requireNotNull(job("accountObserverJob"))
        val deckJob = requireNotNull(job("deckObserverJob"))
        assertTrue("precondition: observers run while the lens lives", accountJob.isActive && deckJob.isActive)

        lens.release()
        idle()

        assertFalse("account observer stopped on release", accountJob.isActive)
        assertFalse("deck observer stopped on release", deckJob.isActive)
    }

    @Test
    fun `two-point mode offers only Again and Good and rejects Hard and Easy`() {
        prefs.jitenUseTwoGrades = true
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, "{}")
        transport.respond(200, lookupBody(5))
        startLens()
        val expected = currentControls(addable = true).copy(twoGrades = true)
        awaitUntil("two-point bottom controls") {
            val controls = jitenRow().jiten
            controls == expected &&
                controls.jitenAgainAction() != null &&
                controls.jitenGoodAction() != null &&
                controls.jitenHardAction() == null &&
                controls.jitenEasyAction() == null
        }
        val reviewsBefore = transport.calls.count { it.url.endsWith("/srs/review") }
        val generation = repo.currentAccountGeneration()
        showingLens()!!.tapRowForTest(jitenRow().id, DefAction.jitenHard(generation))
        showingLens()!!.tapRowForTest(jitenRow().id, DefAction.jitenEasy(generation))
        idle()
        assertEquals(reviewsBefore, transport.calls.count { it.url.endsWith("/srs/review") })
        assertNull(ShadowToast.getTextOfLatestToast())

        showingLens()!!.tapRowForTest(jitenRow().id, goodAction())
        awaitUntil("two-point good toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.jiten_reviewed_good_toast)
        }
        val review = transport.calls.single { it.url.endsWith("/srs/review") }
        assertTrue(review.body!!.contains("\"rating\":3"))
    }

    @Test
    fun `Add sends the sentence captured at tap time from the displayed source text and refreshes the row`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respond(200, """{"success":true,"sentenceStored":true}""")
        transport.respond(200, lookupBody(5))
        startLens()
        awaitControls(addable = true)

        // A later displayed-text change must not alter the sentence captured
        // when this lens opened from the tap.
        text.value = "別の文。"
        showingLens()!!.tapRowForTest(jitenRow().id, addAction())

        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.jiten_saved_word_with_sentence)
        }
        val add = transport.calls.single { it.url.endsWith("/srs/study-decks/9/words") }
        val body = add.body!!
        assertTrue(body, body.contains("\"wordId\":3"))
        assertTrue(body, body.contains("\"sentence\":\"猫が**食べる**。\""))
        awaitControls(addable = false)
        awaitUntil("add source color callback") { stateChanges.isNotEmpty() }
        assertEquals(listOf("食べる" to listOf(JitenStatusKind.MASTERED)), stateChanges)
        assertTrue("add keeps the bottom lens up", lens.isShowing)
    }

    @Test
    fun `a double tap on review sends one review`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respondDelayed(200, "{}", gate) { entered.complete(Unit) }
        transport.respond(200, lookupBody(5))
        startLens()
        awaitControls(addable = true)

        val id = jitenRow().id
        showingLens()!!.tapRowForTest(id, goodAction())
        awaitUntil("review in flight") { entered.isCompleted }
        showingLens()!!.tapRowForTest(id, goodAction())
        idle()
        assertEquals(1, transport.calls.count { it.url.endsWith("/srs/review") })

        gate.complete(Unit)
        awaitUntil("review success toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.jiten_reviewed_good_toast)
        }
        awaitControls(addable = false)
        assertEquals(1, transport.calls.count { it.url.endsWith("/srs/review") })
    }

    @Test
    fun `an account rotation during review clears controls, reports failure, and emits no stale color`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respondDelayed(200, "{}", gate) { entered.complete(Unit) }
        startLens()
        awaitControls(addable = true)

        showingLens()!!.tapRowForTest(jitenRow().id, goodAction())
        awaitUntil("review in flight") { entered.isCompleted }
        runBlocking { repo.disconnect().getOrThrow() }
        awaitUntil("account change clears the bottom lens controls") {
            jitenRow().jiten == null
        }

        gate.complete(Unit)
        awaitUntil("stale review reports failure") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.jiten_review_failed)
        }
        assertTrue("the old review never recolors a source span", stateChanges.isEmpty())
        assertNull("the old review never restores controls", jitenRow().jiten)
    }

    @Test
    fun `a failed review shows a failure toast and keeps the bottom controls`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(500, """{"error":"do not show"}""")
        startLens()
        awaitControls(addable = true)

        showingLens()!!.tapRowForTest(jitenRow().id, againAction())

        awaitUntil("review failure toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.jiten_review_failed)
        }
        assertEquals(currentControls(addable = true), jitenRow().jiten)
        assertTrue("a failed review recolors nothing", stateChanges.isEmpty())
    }

    @Test
    fun `a fresh membership check rejects Add when the word is now in Jiten`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startLens()
        awaitControls(addable = true)
        val add = addAction()
        transport.respond(200, lookupBody(5))
        ShadowToast.reset()
        val addCalls = transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") }

        showingLens()!!.tapRowForTest(jitenRow().id, add)

        awaitUntil("rejected add toast") {
            ShadowToast.getTextOfLatestToast() == activity.getString(R.string.jiten_save_failed)
        }
        awaitControls(addable = false)
        assertEquals(
            addCalls,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
        assertEquals(
            2,
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") },
        )
    }

    @Test
    fun `a stale Add binding after a deck switch is rejected before dispatch`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        startLens()
        awaitControls(addable = true)
        val staleAdd = addAction()
        val session = runBlocking { repo.session()!! }
        assertTrue(runBlocking { repo.selectDeck(session, JitenStudyDeck(11, "Other", 2)) })
        awaitUntil("deck change republishes the bottom controls") {
            jitenRow().jiten?.deckRevision == repo.currentDeckRevision()
        }
        val addCalls = transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") }
        ShadowToast.reset()

        showingLens()!!.tapRowForTest(jitenRow().id, staleAdd)
        repeat(5) {
            idle()
            Thread.sleep(5)
        }

        assertEquals(
            addCalls,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    private companion object {
        val EAT = DictionaryEntry(
            slug = "食べる",
            packId = 3L,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(Headword("食べる", "たべる"), Headword("食べる", "たべた")),
            senses = listOf(
                Sense(listOf("to eat"), listOf("verb"), emptyList(), emptyList(), emptyList()),
            ),
        )
    }
}
