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
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.TestSecretCodec
import com.playtranslate.jiten.JitenCache
import com.playtranslate.jiten.JitenClient
import com.playtranslate.jiten.JitenKey
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenSaveOutcome
import com.playtranslate.jiten.JitenStudyDeck
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.RecordingTransport
import com.playtranslate.jiten.saveWordToJiten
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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

        val EAT_EN = DictionaryEntry(
            slug = "eat",
            packId = 4L,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(Headword("eat", null)),
            senses = listOf(Sense(listOf("to eat"), listOf("verb"), emptyList(), emptyList(), emptyList())),
        )

        const val RESOLVED = """{"resolved":[{"word":"食べる","reading":"たべる","wordId":3,"readingIndex":0}]}"""
        const val ADDED = """{"success":true,"sentenceStored":null}"""
    }

    private fun lookupBody(vararg states: Int, decks: List<Int> = emptyList()): String =
        com.playtranslate.jiten.jitenLookupBody(states.toList(), decks)

    private fun activeDeckBody(deckId: Int = 9) =
        """[{"userStudyDeckId":$deckId,"name":"Mining","deckType":2,"isActive":true}]"""

    private fun inactiveDeckBody(deckId: Int = 9) =
        """[{"userStudyDeckId":$deckId,"name":"Mining","deckType":2,"isActive":false}]"""

    private class FakeEngine : SourceLanguageEngine {
        override val profile = SourceLanguageProfiles[SourceLangId.JA]
        override suspend fun preload(): PreloadResult = PreloadResult.Success
        override suspend fun tokenize(text: String): List<TokenSpan> = listOf(TokenSpan(text, text))
        override suspend fun lookup(word: String, reading: String?): DictionaryResponse? =
            if (word == "食べる") DictionaryResponse(listOf(EAT)) else null
        override fun close() {}
    }

    private class FakeEnEngine : SourceLanguageEngine {
        override val profile = SourceLanguageProfiles[SourceLangId.EN]
        override suspend fun preload(): PreloadResult = PreloadResult.Success
        override suspend fun tokenize(text: String): List<TokenSpan> = listOf(TokenSpan(text, text))
        override suspend fun lookup(word: String, reading: String?): DictionaryResponse? =
            if (word == "eat") DictionaryResponse(listOf(EAT_EN)) else null
        override fun close() {}
    }

    private class QuietUi : WordDetailBinder.Ui {
        var alive = true
        val reviews = mutableListOf<WordDetailBinder.WordAnkiArgs>()
        override val isAlive: Boolean get() = alive
        override fun sentenceContext(): SentenceContext? = null
        override fun wordLens(): WordLensHost? = null
        override fun openDictionaryWord(word: String, reading: String?, surface: String?, lookupForm: String, lookupReading: String?) {}
        override fun openWordDetail(word: String, reading: String?, surface: String?, lookupForm: String, lookupReading: String?) {}
        override fun openAnkiReview(args: WordDetailBinder.WordAnkiArgs) { reviews += args }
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
    private lateinit var cache: JitenCache
    private lateinit var repo: JitenRepository
    private lateinit var controller: ActivityController<Host>
    private lateinit var activity: Host
    private lateinit var root: View
    private lateinit var binder: WordDetailBinder
    private val ui = QuietUi()
    private val engine = FakeEngine()
    private val failures = mutableListOf<Throwable>()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> synchronized(failures) { failures += e } },
    )

    private fun sp() = app.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    @Suppress("UNCHECKED_CAST")
    private val engines: ConcurrentHashMap<SourceLangId, SourceLanguageEngine>
        get() = ReflectionHelpers.getStaticField(SourceLanguageEngines::class.java, "cache")

    @Before fun setUp() {
        sp().edit().clear().commit()
        failures.clear()
        ui.reviews.clear()
        dir = Files.createTempDirectory("word-jiten-save").toFile()
        prefs = Prefs(app, TestSecretCodec())
        prefs.sourceLang = "ja"
        prefs.setTarget("en")
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining", true))
        prefs.jitenShowStatus = false
        prefs.jitenShowFrequency = false
        cache = JitenCache(File(dir, "cache.json"))
        repo = JitenRepository(
            prefs,
            JitenClient(transport),
            cache,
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
        SourceLanguageEngines.release(SourceLangId.EN)
        sp().edit().clear().commit()
        dir.deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settle() {
        repeat(20) {
            Thread.sleep(5)
            idle()
        }
    }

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

    private fun all(v: View): List<View> =
        listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } }.orEmpty())

    private fun bindWord(word: String) {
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
    }

    private fun openWord(word: String) {
        bindWord(word)
        awaitUntil("lookup answered and Jiten save pill shown") {
            jitenPill.visibility == View.VISIBLE &&
                (0 until content.childCount).none { content.getChildAt(it) is ProgressBar }
        }
    }

    private fun awaitDefinitionsAndAnki() {
        awaitUntil("definitions and Anki are built") {
            (0 until content.childCount).none { content.getChildAt(it) is ProgressBar } &&
                all(root).any {
                    it.id == R.id.tvGroupTitle &&
                        (it as TextView).text == activity.getString(R.string.word_detail_group_definitions)
                } &&
                root.findViewById<View>(R.id.btnWordAddToAnki).isVisible
        }
    }

    @Test
    fun `stale save completion after account change shows no toast and clears the pill`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(200, ADDED, gate) { entered.complete(Unit) }
        openWord("食べる")

        jitenPill.performClick()
        awaitUntil("add request in flight") { entered.isCompleted }
        assertEquals(6, transport.calls.size)
        assertTrue("save request targets the deck", transport.calls.last().url.endsWith("/srs/study-decks/9/words"))
        assertFalse("pill blocks taps while saving", jitenPill.isEnabled)

        runBlocking { repo.disconnect().getOrThrow() }
        awaitUntil("account change hides the in-flight save pill") {
            jitenPill.visibility != View.VISIBLE && !jitenPill.isEnabled
        }
        gate.complete(Unit)
        repeat(10) {
            Thread.sleep(5)
            idle()
        }

        assertTrue("stale save must not show any outcome toast", ShadowToast.getTextOfLatestToast() == null)
        assertFalse("stale completion must not restore the pill", jitenPill.isEnabled)
        assertFalse("save pill stays hidden", jitenPill.isVisible)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `disconnect clears already rendered status chips and save pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        awaitUntil("status chip is on screen") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG) != null
        }
        assertTrue(jitenPill.isVisible)

        runBlocking { repo.disconnect().getOrThrow() }
        awaitUntil("account change clears status controls and save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG) == null &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) == null &&
                jitenPill.visibility != View.VISIBLE
        }
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `mastered status hides the save pill for a word already in Jiten`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(5))
        bindWord("食べる")

        awaitUntil("mastered status renders and hides the save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: Mastered" &&
                !jitenPill.isVisible && !jitenPill.isEnabled
        }
        assertFalse("save pill stays hidden for a Jiten word", jitenPill.isVisible)
        assertFalse("hidden save pill is disabled", jitenPill.isEnabled)
        assertEquals(
            app.resources.getDimensionPixelSize(R.dimen.pt_anki_pill_clearance),
            content.paddingBottom,
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `new status keeps the save pill visible`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")

        awaitUntil("new status renders and keeps the save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                jitenPill.isVisible && jitenPill.isEnabled &&
                (0 until content.childCount).none { content.getChildAt(it) is ProgressBar }
        }
        assertEquals(
            app.resources.getDimensionPixelSize(R.dimen.pt_two_pills_clearance),
            content.paddingBottom,
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `tracked word with new state hides the save pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        val session = runBlocking { repo.session()!! }
        cache.bindOwner(session.owner)
        cache.replaceTracked(session.owner, listOf(JitenKey(3, 0)), 1000L)
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")

        awaitUntil("tracked new word renders New and hides save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                !jitenPill.isVisible && !jitenPill.isEnabled
        }
        assertFalse("tracked membership hides the New save pill", jitenPill.isVisible)
        assertEquals(
            app.resources.getDimensionPixelSize(R.dimen.pt_anki_pill_clearance),
            content.paddingBottom,
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `unmastering a word reveals the save pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(5))
        bindWord("食べる")

        awaitUntil("mastered status hides the save pill and offers unmaster") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: Mastered" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Unmaster in Jiten" &&
                !jitenPill.isVisible
        }
        val statusPill = root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)!!
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!

        transport.respond(200, lookupBody(5))
        transport.respond(200, "{}")
        transport.respond(200, lookupBody(0))
        actionPill.performClick()
        awaitUntil("unmaster reveals the save pill") {
            statusPill.text.toString() == "Jiten: New" &&
                actionPill.text.toString() == "Master in Jiten" &&
                jitenPill.isVisible && jitenPill.isEnabled
        }
        assertEquals(
            app.getString(R.string.jiten_status_unmastered_toast),
            ShadowToast.getTextOfLatestToast(),
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `corrupted Jiten deck preference leaves Japanese definitions and Anki usable`() {
        sp().edit().putString("jiten_deck_id", "not-an-int").commit()
        bindWord("食べる")
        awaitDefinitionsAndAnki()

        assertTrue("no Jiten save pill on a corrupted deck pref", jitenPill.visibility != View.VISIBLE)
        root.findViewById<View>(R.id.btnWordAddToAnki).performClick()
        idle()
        assertEquals(listOf("食べる"), ui.reviews.map { it.word })
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `corrupted Jiten deck preference is unread on a non-Japanese page`() {
        prefs.sourceLang = "en"
        engines[SourceLangId.EN] = FakeEnEngine()
        sp().edit().putString("jiten_deck_id", "not-an-int").commit()
        bindWord("eat")
        awaitDefinitionsAndAnki()

        assertTrue("no Jiten save pill for a non-Japanese page", jitenPill.visibility != View.VISIBLE)
        root.findViewById<View>(R.id.btnWordAddToAnki).performClick()
        idle()
        assertEquals(listOf("eat"), ui.reviews.map { it.word })
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `stale save completion after deck change shows no toast`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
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
        awaitUntil("stale save completion hides the pill") {
            !jitenPill.isVisible && !jitenPill.isEnabled
        }
        repeat(5) {
            Thread.sleep(5)
            idle()
        }

        assertNull(ShadowToast.getTextOfLatestToast())
        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
    }

    @Test
    fun `replacement account and deck selection keep save pill hidden without fresh membership`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        assertTrue(jitenPill.isVisible)
        assertTrue(jitenPill.isEnabled)

        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        awaitUntil("replacement account resets deck and hides save pill") {
            !jitenPill.isVisible && !jitenPill.isEnabled
        }

        val newSession = runBlocking { repo.session()!! }
        assertTrue(
            runBlocking {
                repo.selectDeck(newSession, JitenStudyDeck(12, "Replacement", 2))
            },
        )
        repeat(5) {
            Thread.sleep(5)
            idle()
        }
        assertFalse("membership is unknown under the new account", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `replacement account clears mastered membership and keeps pill hidden after deck selection`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(5))
        bindWord("食べる")

        awaitUntil("mastered status hides the save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: Mastered" &&
                !jitenPill.isVisible && !jitenPill.isEnabled
        }

        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        awaitUntil("replacement account clears chips and hides save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG) == null &&
                !jitenPill.isVisible && !jitenPill.isEnabled
        }

        val newSession = runBlocking { repo.session()!! }
        assertTrue(
            runBlocking {
                repo.selectDeck(newSession, JitenStudyDeck(12, "Replacement", 2))
            },
        )
        repeat(5) {
            Thread.sleep(5)
            idle()
        }
        assertFalse("no membership read exists for the replacement account", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `dead page does not restore save pill after stale completion`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(200, ADDED, gate) { entered.complete(Unit) }
        openWord("食べる")

        jitenPill.performClick()
        awaitUntil("add request in flight") { entered.isCompleted }
        ui.alive = false
        gate.complete(Unit)
        awaitUntil("dead page keeps save pill hidden") {
            !jitenPill.isVisible && !jitenPill.isEnabled
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `deck selection during gated save keeps loading pill until it finishes`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(200, ADDED, gate) { entered.complete(Unit) }
        openWord("食べる")

        jitenPill.performClick()
        awaitUntil("add request in flight") { entered.isCompleted }
        assertFalse("pill blocks taps while saving", jitenPill.isEnabled)

        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        awaitUntil("replacement account resets deck and hides save pill") {
            !jitenPill.isVisible && !jitenPill.isEnabled
        }

        val newSession = runBlocking { repo.session()!! }
        assertTrue(
            runBlocking {
                repo.selectDeck(newSession, JitenStudyDeck(12, "Replacement", 2))
            },
        )
        repeat(5) {
            Thread.sleep(5)
            idle()
        }
        assertFalse("no membership read exists for the replacement account", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)

        gate.complete(Unit)
        awaitUntil("stale completion clears loading state") {
            jitenPill.getChildAt(0).isVisible &&
                (0 until jitenPill.childCount).none {
                    val child = jitenPill.getChildAt(it)
                    child is ProgressBar && child.isVisible
                }
        }
        repeat(5) {
            Thread.sleep(5)
            idle()
        }
        assertFalse("stale completion must not restore the stale pill", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertNull(ShadowToast.getTextOfLatestToast())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `status chips off hides pill for a mastered word`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(5))
        bindWord("食べる")
        awaitDefinitionsAndAnki()
        settle()

        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertNull(root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG))
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `status chips off hides pill for static deck membership with New state`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0, decks = listOf(9)))
        bindWord("食べる")
        awaitDefinitionsAndAnki()
        settle()

        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertNull(root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG))
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `status chips off hides pill for a tracked word`() {
        val session = runBlocking { repo.session()!! }
        cache.bindOwner(session.owner)
        cache.replaceTracked(session.owner, listOf(JitenKey(3, 0)), 1000L)
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")
        awaitDefinitionsAndAnki()
        settle()

        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `pill stays hidden while membership lookup is pending and shows on authoritative New`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respondDelayed(200, lookupBody(0), gate) { entered.complete(Unit) }
        bindWord("食べる")
        awaitUntil("membership lookup in flight") { entered.isCompleted }
        awaitDefinitionsAndAnki()
        settle()
        assertFalse("pill is hidden while membership is unknown", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)

        gate.complete(Unit)
        awaitUntil("authoritative New shows the pill") {
            jitenPill.isVisible && jitenPill.isEnabled
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `pill stays hidden when membership lookup fails even with cached New state`() {
        val session = runBlocking { repo.session()!! }
        cache.bindOwner(session.owner)
        cache.putStates(session.owner, JitenKey(3, 0), listOf(0))
        transport.respond(200, RESOLVED)
        transport.respond(503, """{}""")
        bindWord("食べる")
        awaitUntil("lookup attempted") {
            transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") } == 1
        }
        awaitDefinitionsAndAnki()
        settle()

        assertFalse("non-authoritative cache cannot unhide the pill", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `stale rendered pill tap after deck change writes nothing and hides`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        assertTrue(jitenPill.isVisible && jitenPill.isEnabled)
        val session = runBlocking { repo.session()!! }
        // Change the deck from a background dispatcher so the Main observer has
        // not yet repainted the rendered pill; the tap itself must reject the
        // stale binding rather than saving to the new deck.
        runBlocking {
            withContext(Dispatchers.Default) {
                repo.selectDeck(session, JitenStudyDeck(11, "Other", 2))
            }
        }
        assertTrue("rendered pill is still the stale eligible one", jitenPill.isVisible && jitenPill.isEnabled)
        val addCalls = transport.calls.count {
            it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
        }

        jitenPill.performClick()
        idle()
        settle()

        assertEquals(
            addCalls,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertNull(ShadowToast.getTextOfLatestToast())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `account switch while membership lookup is pending leaves pill hidden and writes nothing`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respondDelayed(200, lookupBody(0), gate) { entered.complete(Unit) }
        bindWord("食べる")
        awaitUntil("membership lookup in flight") { entered.isCompleted }
        awaitDefinitionsAndAnki()

        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        gate.complete(Unit)
        settle()

        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `unmastering keeps save pill hidden while static deck membership remains`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(5, decks = listOf(9)))
        bindWord("食べる")

        awaitUntil("mastered decked word hides pill and offers unmaster") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: Mastered" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Unmaster in Jiten" &&
                !jitenPill.isVisible
        }
        val statusPill = root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)!!
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!

        transport.respond(200, lookupBody(5, decks = listOf(9)))
        transport.respond(200, "{}")
        transport.respond(200, lookupBody(0, decks = listOf(9)))
        actionPill.performClick()
        awaitUntil("status returns to New while remaining in the deck") {
            statusPill.text.toString() == "Jiten: New" &&
                actionPill.text.toString() == "Master in Jiten"
        }
        settle()
        assertFalse("deck membership still hides the save pill", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `mastering with failed read-back hides save pill and blocks add`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")

        awaitUntil("New status offers Master and save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Master in Jiten" &&
                jitenPill.isVisible && jitenPill.isEnabled
        }
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!
        val writeGate = CompletableDeferred<Unit>()
        val writeEntered = CompletableDeferred<Unit>()
        transport.respond(200, lookupBody(0))
        transport.respondDelayed(200, """{"success":true}""", writeGate) {
            writeEntered.complete(Unit)
        }
        // Incomplete/deckless read-back: write succeeded, membership unknown.
        transport.respond(200, """{"result":[[0]]}""")

        actionPill.performClick()
        awaitUntil("master write in flight") { writeEntered.isCompleted }
        assertFalse("membership is unknown during the action", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)

        writeGate.complete(Unit)
        awaitUntil("failed read-back removes action and keeps pill hidden") {
            root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) == null &&
                !jitenPill.isVisible && !jitenPill.isEnabled
        }
        val addCalls = transport.calls.count {
            it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
        }
        jitenPill.performClick()
        idle()
        settle()
        assertEquals(0, addCalls)
        assertEquals(
            addCalls,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `non-authoritative no-op status update does not unhide save pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(5))
        bindWord("食べる")

        awaitUntil("Mastered offers Unmaster and hides pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: Mastered" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Unmaster in Jiten" &&
                !jitenPill.isVisible
        }
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!
        // Live re-check now says New, so Unmaster is a no-op with a cached-state
        // (non-authoritative) update.
        transport.respond(200, lookupBody(0))

        actionPill.performClick()
        awaitUntil("status becomes New with Master action") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                actionPill.text.toString() == "Master in Jiten"
        }
        settle()
        assertFalse("non-authoritative update must not claim absent", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `ambiguous add failure hides save pill and blocks retry`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respond(500, """{"secret":"do-not-show"}""")
        openWord("食べる")
        val before = transport.calls.count {
            it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
        }

        jitenPill.performClick()
        awaitUntil("save failure toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_failed)
        }
        awaitUntil("ambiguous failure hides pill and clears loading") {
            !jitenPill.isVisible &&
                !jitenPill.isEnabled &&
                jitenPill.getChildAt(0).isVisible &&
                (0 until jitenPill.childCount).none {
                    val child = jitenPill.getChildAt(it)
                    child is ProgressBar && child.isVisible
                }
        }
        val after = transport.calls.count {
            it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
        }
        assertEquals(before + 1, after)

        jitenPill.performClick()
        idle()
        settle()
        assertEquals(
            after,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `stale status membership callback after ambiguous Add cannot restore pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Master in Jiten" &&
                jitenPill.isVisible && jitenPill.isEnabled
        }
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!

        val addGate = CompletableDeferred<Unit>()
        val addEntered = CompletableDeferred<Unit>()
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(500, """{}""", addGate) { addEntered.complete(Unit) }
        jitenPill.performClick()
        awaitUntil("add request in flight") { addEntered.isCompleted }

        // A status action started while Add is pending; hold its authoritative
        // read-back (which observes absence) until after the Add fails.
        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        val readBackGate = CompletableDeferred<Unit>()
        val readBackEntered = CompletableDeferred<Unit>()
        transport.respondDelayed(200, lookupBody(0), readBackGate) {
            readBackEntered.complete(Unit)
        }
        actionPill.performClick()
        awaitUntil("status read-back held") { readBackEntered.isCompleted }
        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)

        addGate.complete(Unit)
        awaitUntil("ambiguous Add failure toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_failed)
        }
        awaitUntil("ambiguous Add failure leaves pill hidden") {
            !jitenPill.isVisible && !jitenPill.isEnabled
        }
        val addCalls = transport.calls.count {
            it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
        }
        assertEquals(1, addCalls)

        readBackGate.complete(Unit)
        awaitUntil("held status read-back delivered") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_status_unchanged)
        }
        settle()
        assertFalse("stale absence callback must not restore Save", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)

        jitenPill.performClick()
        idle()
        settle()
        assertEquals(
            addCalls,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `status absence callback after definite Add rejection restores save pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Master in Jiten" &&
                jitenPill.isVisible && jitenPill.isEnabled
        }
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!

        val addGate = CompletableDeferred<Unit>()
        val addEntered = CompletableDeferred<Unit>()
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(404, """{}""", addGate) { addEntered.complete(Unit) }
        jitenPill.performClick()
        awaitUntil("add request in flight") { addEntered.isCompleted }

        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        val readBackGate = CompletableDeferred<Unit>()
        val readBackEntered = CompletableDeferred<Unit>()
        transport.respondDelayed(200, lookupBody(0), readBackGate) {
            readBackEntered.complete(Unit)
        }
        actionPill.performClick()
        awaitUntil("status read-back held") { readBackEntered.isCompleted }
        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)

        addGate.complete(Unit)
        awaitUntil("deck missing toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_deck_missing)
        }
        awaitUntil("definitive rejection cleans up while callback is held") {
            !jitenPill.isVisible &&
                !jitenPill.isEnabled &&
                jitenPill.getChildAt(0).isVisible &&
                (0 until jitenPill.childCount).none {
                    val child = jitenPill.getChildAt(it)
                    child is ProgressBar && child.isVisible
                }
        }
        val addCalls = transport.calls.count {
            it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
        }
        assertEquals(1, addCalls)

        readBackGate.complete(Unit)
        awaitUntil("held status read-back delivered") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_status_unchanged)
        }
        awaitUntil("absence callback after rejection restores pill") {
            jitenPill.isVisible && jitenPill.isEnabled
        }
        assertEquals(
            addCalls,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `buffered status absence callback during definite Add rejection restores save pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Master in Jiten" &&
                jitenPill.isVisible && jitenPill.isEnabled
        }
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!

        val addGate = CompletableDeferred<Unit>()
        val addEntered = CompletableDeferred<Unit>()
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(404, """{}""", addGate) { addEntered.complete(Unit) }
        jitenPill.performClick()
        awaitUntil("add request in flight") { addEntered.isCompleted }

        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        val readBackGate = CompletableDeferred<Unit>()
        val readBackEntered = CompletableDeferred<Unit>()
        transport.respondDelayed(200, lookupBody(0), readBackGate) {
            readBackEntered.complete(Unit)
        }
        actionPill.performClick()
        awaitUntil("status read-back held") { readBackEntered.isCompleted }

        readBackGate.complete(Unit)
        awaitUntil("held status read-back delivered while Add pending") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_status_unchanged)
        }
        settle()
        assertFalse("pending callback cannot restore before outcome", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)

        addGate.complete(Unit)
        awaitUntil("deck missing toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_deck_missing)
        }
        awaitUntil("buffered absence callback restores pill on rejection") {
            jitenPill.isVisible && jitenPill.isEnabled
        }
        assertEquals(
            1,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `non-ambiguous deck-missing outcome keeps save pill eligible`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respond(404, """{}""")
        openWord("食べる")

        jitenPill.performClick()
        awaitUntil("deck missing toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_deck_missing)
        }
        awaitUntil("deck-missing outcome restores the pill") {
            jitenPill.isVisible &&
                jitenPill.isEnabled &&
                jitenPill.getChildAt(0).isVisible &&
                (0 until jitenPill.childCount).none {
                    val child = jitenPill.getChildAt(it)
                    child is ProgressBar && child.isVisible
                }
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `detail save rechecks membership and blocks repeat add`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        val lookupsBefore = transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") }

        transport.respond(200, lookupBody(0, decks = listOf(9)))
        jitenPill.performClick()
        awaitUntil("fresh membership hides the pill") {
            !jitenPill.isVisible && !jitenPill.isEnabled &&
                transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") } ==
                lookupsBefore + 1
        }
        settle()
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertNull("no misleading save toast", ShadowToast.getTextOfLatestToast())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `fresh membership failure hides save pill and sends no add`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        transport.respond(503, """{}""")

        jitenPill.performClick()
        awaitUntil("fresh membership failure toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_failed)
        }
        awaitUntil("fresh membership failure hides pill") {
            !jitenPill.isVisible &&
                !jitenPill.isEnabled &&
                jitenPill.getChildAt(0).isVisible &&
                (0 until jitenPill.childCount).none {
                    val child = jitenPill.getChildAt(it)
                    child is ProgressBar && child.isVisible
                }
        }
        settle()
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `account change during fresh membership check aborts without write`() {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        transport.respondDelayed(200, lookupBody(0), gate) { entered.complete(Unit) }

        jitenPill.performClick()
        awaitUntil("fresh membership check in flight") { entered.isCompleted }
        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        gate.complete(Unit)
        settle()

        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `inactive selected deck hides save pill and sends no save`() {
        prefs.jitenDeckIsActive = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")
        awaitDefinitionsAndAnki()
        settle()

        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        jitenPill.performClick()
        idle()
        settle()
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `inactive deck discovered at save time refuses save and refreshes flag`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        assertTrue(prefs.jitenDeckIsActive)

        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, inactiveDeckBody())
        jitenPill.performClick()
        awaitUntil("deck refresh hides the pill") {
            transport.calls.count { it.method == "GET" && it.url.endsWith("/srs/study-decks") } == 1 &&
                !jitenPill.isVisible && !jitenPill.isEnabled
        }
        settle()
        assertFalse(prefs.jitenDeckIsActive)
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `fresh membership present reopens callbacks for later absence`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Master in Jiten" &&
                jitenPill.isVisible && jitenPill.isEnabled
        }
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!

        transport.respond(200, lookupBody(5))
        jitenPill.performClick()
        awaitUntil("fresh membership present hides the pill") {
            !jitenPill.isVisible && !jitenPill.isEnabled
        }
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )

        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(0))
        actionPill.performClick()
        awaitUntil("later authoritative absence restores the pill") {
            jitenPill.isVisible && jitenPill.isEnabled
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `failed fresh precheck discards buffered callback and reopens gate`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Master in Jiten" &&
                jitenPill.isVisible && jitenPill.isEnabled
        }
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!
        val freshGate = CompletableDeferred<Unit>()
        val freshEntered = CompletableDeferred<Unit>()
        transport.respondDelayed(503, """{}""", freshGate) { freshEntered.complete(Unit) }
        jitenPill.performClick()
        awaitUntil("fresh membership check in flight") { freshEntered.isCompleted }

        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(0))
        actionPill.performClick()
        awaitUntil("buffered absence delivered during precheck") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_status_unchanged)
        }
        settle()
        assertFalse("pending callback cannot restore while gated", jitenPill.isVisible)

        freshGate.complete(Unit)
        awaitUntil("fresh precheck failure toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_failed)
        }
        awaitUntil("failed precheck hides pill and clears loading") {
            !jitenPill.isVisible &&
                !jitenPill.isEnabled &&
                jitenPill.getChildAt(0).isVisible &&
                (0 until jitenPill.childCount).none {
                    val child = jitenPill.getChildAt(it)
                    child is ProgressBar && child.isVisible
                }
        }
        settle()
        assertFalse("stale buffered absence must not replay on failure", jitenPill.isVisible)
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )

        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(0))
        actionPill.performClick()
        awaitUntil("later valid callback restores the pill") {
            jitenPill.isVisible && jitenPill.isEnabled
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `word already in destination deck hides pill without POST or saved toast`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        transport.respond(200, lookupBody(0))
        transport.respond(200, """[{"wordId":3,"readingIndex":0}]""")

        jitenPill.performClick()
        awaitUntil("already-in-deck hides pill") {
            !jitenPill.isVisible && !jitenPill.isEnabled
        }
        settle()
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks") })
        assertNull("no misleading saved toast", ShadowToast.getTextOfLatestToast())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `word keys preflight failure leaves Save eligible and callbacks usable`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            root.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)
                ?.text?.toString() == "Jiten: New" &&
                root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)
                    ?.text?.toString() == "Master in Jiten" &&
                jitenPill.isVisible && jitenPill.isEnabled
        }
        val actionPill = root.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!
        transport.respond(200, lookupBody(0))
        transport.respond(503, """{}""")

        jitenPill.performClick()
        awaitUntil("preflight failure toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_failed)
        }
        awaitUntil("preflight failure leaves pill eligible") {
            jitenPill.isVisible && jitenPill.isEnabled
        }
        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )

        // Callback gate reopened: an action invalidation hides the pill and
        // its authoritative absence read-back restores it.
        val readBackGate = CompletableDeferred<Unit>()
        val readBackEntered = CompletableDeferred<Unit>()
        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respondDelayed(200, lookupBody(0), readBackGate) {
            readBackEntered.complete(Unit)
        }
        actionPill.performClick()
        awaitUntil("action read-back held") { readBackEntered.isCompleted }
        assertFalse("callback gate is open after preflight failure", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        readBackGate.complete(Unit)
        awaitUntil("absence callback restores pill") {
            jitenPill.isVisible && jitenPill.isEnabled
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `overlapping lens save waits for detail save and does not double post`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        val studyGate = CompletableDeferred<Unit>()
        val studyEntered = CompletableDeferred<Unit>()
        transport.respondDelayed(200, activeDeckBody(), studyGate) {
            studyEntered.complete(Unit)
        }
        jitenPill.performClick()
        awaitUntil("detail save holds study-decks") { studyEntered.isCompleted }
        val callsWhileHeld = transport.calls.size
        val session = runBlocking { repo.session()!! }
        val lensIdentity = JitenWordIdentity(3, "食べる", "たべる", "食べる")
        val lensJob = scope.async(Dispatchers.Default) {
            saveWordToJiten(repo, session, lensIdentity, "猫が食べる。")
        }
        repeat(20) {
            Thread.sleep(5)
            idle()
        }
        assertEquals("lens save waits behind detail save", callsWhileHeld, transport.calls.size)
        assertFalse(lensJob.isCompleted)

        transport.respond(200, ADDED)
        transport.respond(200, """[{"wordId":3,"readingIndex":0}]""")
        studyGate.complete(Unit)
        awaitUntil("detail save success toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_saved_word)
        }
        val lensOutcome = runBlocking { withTimeout(5_000) { lensJob.await() } }
        assertEquals(JitenSaveOutcome.AlreadyInDeck, lensOutcome)
        assertEquals(
            1,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertEquals(app.getString(R.string.jiten_saved_word), ShadowToast.getTextOfLatestToast())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `inactive destination after eligible render refuses save`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        openWord("食べる")
        prefs.jitenDeckIsActive = false

        jitenPill.performClick()
        idle()
        settle()

        assertEquals(
            0,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        assertFalse(jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `current save shows its toast and hides the pill once the word is in Jiten`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, lookupBody(0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, activeDeckBody())
        transport.respond(200, ADDED)
        openWord("食べる")

        jitenPill.performClick()
        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_saved_word)
        }
        assertEquals(1, transport.calls.count { it.method == "GET" && it.url.endsWith("/srs/study-decks") })
        assertEquals(
            1,
            transport.calls.count {
                it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
            },
        )
        awaitUntil("save completion hides the pill and clears loading") {
            !jitenPill.isVisible &&
                !jitenPill.isEnabled &&
                jitenPill.getChildAt(0).isVisible &&
                (0 until jitenPill.childCount).none {
                    val child = jitenPill.getChildAt(it)
                    child is ProgressBar && child.isVisible
                }
        }
    }
}
