package com.playtranslate.ui

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.TestSecretCodec
import com.playtranslate.jiten.JitenCache
import com.playtranslate.jiten.JitenClient
import com.playtranslate.jiten.JitenRepository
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.ConcurrentHashMap

/**
 * The word page's Jiten save pill against a real [JitenRepository] with a
 * gated transport. Pins the UI boundary: a save that completes after the
 * account/deck changed must not show its (stale) outcome toast, and the
 * pill's loading state must still be restored.
 */
@RunWith(RobolectricTestRunner::class)
class WordDetailJitenSaveTest {

    class Host : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_PlayTranslate)
            super.onCreate(savedInstanceState)
        }
    }

    private companion object {
        val EAT = DictionaryEntry(
            slug = "食べる",
            packId = 3L,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(Headword("食べる", "たべる")),
            senses = listOf(Sense(listOf("to eat"), listOf("verb"), emptyList(), emptyList(), emptyList())),
        )

        const val RESOLVED = """{"resolved":[{"word":"食べる","reading":"たべる","wordId":3,"readingIndex":0}]}"""
        const val ADDED = """{"success":true,"sentenceStored":null}"""
    }

    private class FakeEngine : SourceLanguageEngine {
        override val profile = SourceLanguageProfiles[SourceLangId.JA]
        override suspend fun preload(): PreloadResult = PreloadResult.Success
        override suspend fun tokenize(text: String): List<TokenSpan> = listOf(TokenSpan(text, text))
        override suspend fun lookup(word: String, reading: String?): DictionaryResponse? =
            if (word == "食べる") DictionaryResponse(listOf(EAT)) else null
        override fun close() {}
    }

    private class QuietUi : WordDetailBinder.Ui {
        var alive = true
        override val isAlive: Boolean get() = alive
        override fun sentenceContext(): SentenceContext? = null
        override fun wordLens(): WordLensHost? = null
        override fun openDictionaryWord(word: String, reading: String?, surface: String?, lookupForm: String, lookupReading: String?) {}
        override fun openWordDetail(word: String, reading: String?, surface: String?, lookupForm: String, lookupReading: String?) {}
        override fun openAnkiReview(args: WordDetailBinder.WordAnkiArgs) {}
        override fun openFieldMapping(result: AnkiSendResult.NeedsMapping, mode: CardMode, fallback: WordDetailBinder.WordAnkiArgs) {}
        override fun present(builder: OverlayAlert.Builder) {}
        override fun launchOneTap(
            send: suspend () -> Pair<AnkiSendResult, CardMode>,
            presentResult: (Pair<AnkiSendResult, CardMode>) -> Unit,
        ) {}
        override fun onAskNeedsLlm() {}
    }

    private val app: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dir: File
    private lateinit var prefs: Prefs
    private val transport = RecordingTransport()
    private lateinit var repo: JitenRepository
    private lateinit var controller: ActivityController<Host>
    private lateinit var activity: Host
    private lateinit var root: View
    private lateinit var binder: WordDetailBinder
    private val ui = QuietUi()
    private val engine = FakeEngine()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private fun sp() = app.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    @Suppress("UNCHECKED_CAST")
    private val engines: ConcurrentHashMap<SourceLangId, SourceLanguageEngine>
        get() = ReflectionHelpers.getStaticField(SourceLanguageEngines::class.java, "cache")

    @Before fun setUp() {
        sp().edit().clear().commit()
        dir = Files.createTempDirectory("word-jiten-save").toFile()
        prefs = Prefs(app, TestSecretCodec())
        prefs.sourceLang = "ja"
        prefs.setTarget("en")
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining"))
        prefs.jitenShowStatus = false
        prefs.jitenShowFrequency = false
        repo = JitenRepository(
            prefs,
            JitenClient(transport),
            JitenCache(File(dir, "cache.json")),
        )
        engines[SourceLangId.JA] = engine
        controller = Robolectric.buildActivity(Host::class.java).setup()
        activity = controller.get()
    }

    @After fun tearDown() {
        ui.alive = false
        if (::binder.isInitialized) binder.release()
        scope.cancel()
        if (::controller.isInitialized) {
            controller.pause().stop().destroy()
            idle()
        }
        SourceLanguageEngines.release(SourceLangId.JA)
        sp().edit().clear().commit()
        dir.deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            idle()
            if (done()) return
            check(System.currentTimeMillis() < deadline) { "never: $what" }
            Thread.sleep(5)
        }
    }

    private val content: LinearLayout get() = root.findViewById(R.id.detailContent)
    private val jitenPill: FrameLayout get() = root.findViewById(R.id.btnWordAddToJiten)

    private fun openWord(word: String) {
        root = LayoutInflater.from(activity).inflate(R.layout.bottom_sheet_word_detail, null)
        activity.setContentView(root)
        binder = WordDetailBinder(
            activity,
            scope,
            ui,
            prefsOverride = prefs,
            jitenRepositoryOverride = repo,
        )
        binder.bind(root, WordDetailBinder.Args(word = word, reading = null, surface = null, screenshotPath = null))
        awaitUntil("lookup answered and Jiten save pill shown") {
            jitenPill.visibility == View.VISIBLE &&
                (0 until content.childCount).none { content.getChildAt(it) is ProgressBar }
        }
    }

    @Test
    fun `stale save completion after account change shows no toast and restores the pill`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respondDelayed(200, ADDED, gate) { entered.complete(Unit) }
        openWord("食べる")

        jitenPill.performClick()
        awaitUntil("add request in flight") { entered.isCompleted }
        assertEquals(2, transport.calls.size)
        assertTrue("save request targets the deck", transport.calls.last().url.endsWith("/srs/study-decks/9/words"))
        assertFalse("pill blocks taps while saving", jitenPill.isEnabled)
        assertEquals("saving hides the pill content", View.INVISIBLE, jitenPill.getChildAt(0).visibility)
        assertEquals("saving shows the spinner", View.VISIBLE, jitenPill.getChildAt(1).visibility)

        runBlocking { repo.disconnect().getOrThrow() }
        gate.complete(Unit)
        awaitUntil("save coroutine restored the pill") { jitenPill.isEnabled }
        repeat(5) {
            Thread.sleep(5)
            idle()
        }

        assertTrue("stale save must not show any outcome toast", ShadowToast.getTextOfLatestToast() == null)
        assertTrue("pill is usable again", jitenPill.isEnabled)
        assertEquals(View.VISIBLE, jitenPill.getChildAt(0).visibility)
    }

    @Test
    fun `stale save completion after deck change shows no toast`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respondDelayed(200, ADDED, gate) { entered.complete(Unit) }
        openWord("食べる")

        jitenPill.performClick()
        awaitUntil("add request in flight") { entered.isCompleted }
        val session = runBlocking { repo.session()!! }
        assertTrue(
            runBlocking {
                repo.selectDeck(session, JitenStudyDeck(11, "Other", 2))
            },
        )
        gate.complete(Unit)
        awaitUntil("save coroutine restored the pill") { jitenPill.isEnabled }
        repeat(5) {
            Thread.sleep(5)
            idle()
        }

        assertNull(ShadowToast.getTextOfLatestToast())
        assertTrue(jitenPill.isEnabled)
    }

    /** A [Mutex] whose first lock acquisition waits for [release]; used to
     *  hold the save coroutine inside `repo.session()` before it can start. */
    private class GatedMutex(
        private val release: CompletableDeferred<Unit>,
        private val delegate: kotlinx.coroutines.sync.Mutex = kotlinx.coroutines.sync.Mutex(),
    ) : kotlinx.coroutines.sync.Mutex by delegate {
        val entered = CompletableDeferred<Unit>()
        override suspend fun lock(owner: Any?) {
            entered.complete(Unit)
            release.await()
            delegate.lock(owner)
        }
    }

    @Test
    fun `cancelling save while waiting for session restores the pill`() {
        openWord("食べる")
        val gate = GatedMutex(CompletableDeferred())
        repo.stateLock = gate

        jitenPill.performClick()
        awaitUntil("save coroutine waiting for the session lock") { gate.entered.isCompleted }
        assertFalse("pill blocks taps while saving", jitenPill.isEnabled)
        assertEquals("saving hides the pill content", View.INVISIBLE, jitenPill.getChildAt(0).visibility)
        assertEquals("saving shows the spinner", View.VISIBLE, jitenPill.getChildAt(1).visibility)

        scope.cancel()
        awaitUntil("cancelled save restored the pill") { jitenPill.isEnabled }
        assertEquals(View.VISIBLE, jitenPill.getChildAt(0).visibility)
        assertEquals(View.GONE, jitenPill.getChildAt(1).visibility)
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `current save still shows its success toast and restores the pill`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, ADDED)
        openWord("食べる")

        jitenPill.performClick()
        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_saved_word)
        }
        awaitUntil("save coroutine restored the pill") { jitenPill.isEnabled }
        assertEquals(View.VISIBLE, jitenPill.getChildAt(0).visibility)
        assertEquals(View.GONE, jitenPill.getChildAt(1).visibility)
    }
}
