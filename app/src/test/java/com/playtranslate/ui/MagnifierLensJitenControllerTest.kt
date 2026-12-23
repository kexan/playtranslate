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
import com.playtranslate.overlay.OverlayHost
import com.playtranslate.overlay.OwnWindows
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dir: File
    private lateinit var prefs: Prefs
    private val transport = RecordingTransport()
    private lateinit var repo: JitenRepository
    private lateinit var host: OverlayHost
    private lateinit var lens: MagnifierLens
    private lateinit var controller: DragLookupController
    private val stateChanges = mutableListOf<Pair<String, List<JitenStatusKind>>>()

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
        dir = Files.createTempDirectory("lens-jiten").toFile()
        prefs = Prefs(ctx, TestSecretCodec())
        prefs.sourceLang = "ja"
        prefs.setTarget("en")
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining"))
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
        controller.onJitenStateChanged = { surface, kinds -> stateChanges += surface to kinds }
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

    private fun lookupBody(vararg states: Int) =
        """{"result":[[${states.joinToString(",")}]]}"""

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

    private fun awaitControls(expected: JitenControls) {
        awaitUntil("lens controls $expected") { jitenRow().jiten == expected }
    }

    @Test
    fun `review buttons stay and add hides once the word is in Jiten, with a refresh and box recolors`() {
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respond(200, "{}")
        transport.respond(200, lookupBody(1))
        startWordLookup()
        awaitControls(JitenControls(addable = true, reviewable = true))

        lens.tapRowForTest(jitenRow().id, DefAction.JITEN_AGAIN)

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

        awaitControls(JitenControls(addable = false, reviewable = true))
        assertEquals(
            listOf("食べる" to listOf(JitenStatusKind.LEARNING)),
            stateChanges,
        )
        assertEquals(4, transport.calls.size)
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
        awaitControls(JitenControls(addable = true, reviewable = true))

        val id = jitenRow().id
        lens.tapRowForTest(id, DefAction.JITEN_GOOD)
        awaitUntil("review in flight") { entered.isCompleted }
        lens.tapRowForTest(id, DefAction.JITEN_GOOD)
        idle()
        assertEquals(1, transport.calls.count { it.url.endsWith("/srs/review") })

        gate.complete(Unit)
        awaitUntil("review success toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_reviewed_good_toast)
        }
        awaitControls(JitenControls(addable = false, reviewable = true))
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
        awaitControls(JitenControls(addable = true, reviewable = true))

        lens.tapRowForTest(jitenRow().id, DefAction.JITEN_AGAIN)

        awaitUntil("review failure toast") {
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_review_failed)
        }
        assertEquals(JitenControls(addable = true, reviewable = true), jitenRow().jiten)
        assertTrue("a failed review recolors nothing", stateChanges.isEmpty())
    }

    @Test
    fun `add sends the word with its sentence, guards double taps, and refreshes the row`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respondDelayed(200, """{"success":true,"sentenceStored":true}""", gate) {
            entered.complete(Unit)
        }
        transport.respond(200, lookupBody(5))
        startWordLookup()
        awaitControls(JitenControls(addable = true, reviewable = true))

        val id = jitenRow().id
        lens.tapRowForTest(id, DefAction.JITEN_ADD)
        awaitUntil("add in flight") { entered.isCompleted }
        lens.tapRowForTest(id, DefAction.JITEN_ADD)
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
        awaitControls(JitenControls(addable = false, reviewable = true))
        assertEquals(listOf("食べる" to listOf(JitenStatusKind.MASTERED)), stateChanges)
        assertEquals(4, transport.calls.size)
    }

    @Test
    fun `an account change during a review does not update status or show success`() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, lookupBody(0))
        transport.respondDelayed(200, "{}", gate) { entered.complete(Unit) }
        startWordLookup()
        awaitControls(JitenControls(addable = true, reviewable = true))

        lens.tapRowForTest(jitenRow().id, DefAction.JITEN_GOOD)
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
        transport.respondDelayed(200, """{"success":true}""", gate) { entered.complete(Unit) }
        startWordLookup()
        awaitControls(JitenControls(addable = true, reviewable = true))

        lens.tapRowForTest(jitenRow().id, DefAction.JITEN_ADD)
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
            1,
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") },
        )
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
