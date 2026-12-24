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
import com.playtranslate.jiten.JitenGate
import com.playtranslate.jiten.JitenKey
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenStudyDeck
import com.playtranslate.jiten.RecordingTransport
import com.playtranslate.jiten.jitenActiveDeckBody
import com.playtranslate.jiten.jitenAddBody
import com.playtranslate.jiten.jitenInactiveDeckBody
import com.playtranslate.jiten.jitenKeysBody
import com.playtranslate.jiten.jitenLookupBody
import com.playtranslate.jiten.jitenResolvedBody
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalForInheritanceCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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

        val RESOLVED = jitenResolvedBody(wordId = 3)
        val ADDED = jitenAddBody()
    }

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
        repo = JitenRepository(prefs, JitenClient(transport), cache)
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

    private fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            idle()
            if (done()) return
            check(System.currentTimeMillis() < deadline) { "never: $what" }
            Thread.sleep(5)
        }
    }

    private fun activeJobs(): Set<Job> = scope.coroutineContext[Job]!!.children.toSet()

    private fun awaitNewJobsDone(before: Set<Job>, what: String) {
        awaitUntil(what) { scope.coroutineContext[Job]!!.children.none { it !in before && it.isActive } }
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

    private fun jitenMembership(): JitenWordMembership =
        ReflectionHelpers.getField<JitenDetailSaveFlow>(binder, "jitenSaveFlow").membership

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

    private fun wordPosts(): Int = transport.calls.count {
        it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
    }

    private fun pillShownEnabled(): Boolean = jitenPill.isVisible && jitenPill.isEnabled

    private fun pillHiddenDisabled(): Boolean = !jitenPill.isVisible && !jitenPill.isEnabled

    private fun loadingCleared(): Boolean =
        jitenPill.getChildAt(0).isVisible &&
            (0 until jitenPill.childCount).none {
                val child = jitenPill.getChildAt(it)
                child is ProgressBar && child.isVisible
            }

    private fun statusChip(): TextView? =
        root.findViewWithTag(JitenWordDetail.STATUS_CHIP_TAG)

    private fun actionChip(): TextView? =
        root.findViewWithTag(JitenWordDetail.ACTION_CHIP_TAG)

    private enum class CallbackOrder { BEFORE_OUTCOME, AFTER_OUTCOME, NONE }

    /** Holds a transport response and captures the coroutine awaiting it so
     *  tests can await that exact coroutine's completion after releasing. */
    @OptIn(InternalForInheritanceCoroutinesApi::class)
    private class CapturingGate(
        private val delegate: CompletableDeferred<Unit> = CompletableDeferred(),
    ) : CompletableDeferred<Unit> by delegate {
        val captured = CompletableDeferred<Unit>()
        var requestJob: Job? = null
            private set

        override suspend fun await(): Unit {
            requestJob = kotlin.coroutines.coroutineContext[Job]
            captured.complete(Unit)
            return delegate.await()
        }

        fun release() = delegate.complete(Unit)
    }

    /** The coroutine launched directly on the binder's scope that owns [job]'s
     *  transport request (the attach job, not its async child). */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun directScopeChild(job: Job): Job {
        var current = job
        while (true) {
            val parent = current.parent ?: return current
            if (parent.parent == null) return current
            current = parent
        }
    }

    private fun resetPage() {
        if (::binder.isInitialized) binder.release()
        cache.clear()
        transport.calls.clear()
        ShadowToast.reset()
    }

    @Test
    fun `authoritative membership gates save pill and chips across display flags`() {
        data class Case(
            val name: String,
            val lookup: String,
            val tracked: Boolean,
            val chipsOn: Boolean,
            val statusText: String?,
            val actionText: String?,
            val pillVisible: Boolean,
            val paddingRes: Int,
        )
        val cases = buildList {
            for (chipsOn in listOf(true, false)) {
                val status = if (chipsOn) "Jiten: New" else null
                val action = if (chipsOn) "Master in Jiten" else null
                add(Case("new chips=$chipsOn", jitenLookupBody(0), false, chipsOn, status, action, true, R.dimen.pt_two_pills_clearance))
                add(Case("mastered chips=$chipsOn", jitenLookupBody(5), false, chipsOn, if (chipsOn) "Jiten: Mastered" else null, if (chipsOn) "Unmaster in Jiten" else null, false, R.dimen.pt_anki_pill_clearance))
                add(Case("tracked chips=$chipsOn", jitenLookupBody(0), true, chipsOn, status, action, false, R.dimen.pt_anki_pill_clearance))
                add(Case("static deck chips=$chipsOn", jitenLookupBody(0, decks = listOf(9)), false, chipsOn, status, action, false, R.dimen.pt_anki_pill_clearance))
            }
        }
        for (case in cases) {
            resetPage()
            prefs.jitenShowStatus = case.chipsOn
            prefs.jitenShowFrequency = false
            if (case.tracked) {
                val owner = runBlocking { repo.session()!! }.owner
                cache.bindOwner(owner)
                cache.replaceTracked(owner, listOf(JitenKey(3, 0)), 1000L)
            }
            transport.respond(200, RESOLVED)
            transport.respond(200, case.lookup)
            bindWord("食べる")
            awaitDefinitionsAndAnki()
            awaitUntil("${case.name} membership applied") { jitenMembership().session != null }
            assertEquals("${case.name} status", case.statusText, statusChip()?.text?.toString())
            assertEquals("${case.name} action", case.actionText, actionChip()?.text?.toString())
            assertEquals("${case.name} pill visible", case.pillVisible, jitenPill.isVisible)
            assertEquals("${case.name} pill enabled", case.pillVisible, jitenPill.isEnabled)
            assertEquals(
                case.name,
                app.resources.getDimensionPixelSize(case.paddingRes),
                content.paddingBottom,
            )
            assertTrue(failures.toString(), failures.isEmpty())
        }
    }

    @Test
    fun `unmastering reveals save pill only when static deck membership is absent`() {
        for (decks in listOf(emptyList<Int>(), listOf(9))) {
            resetPage()
            prefs.jitenShowStatus = true
            prefs.jitenShowFrequency = false
            transport.respond(200, RESOLVED)
            transport.respond(200, jitenLookupBody(5, decks = decks))
            bindWord("食べる")
            awaitUntil("mastered status hides pill and offers unmaster") {
                statusChip()?.text?.toString() == "Jiten: Mastered" &&
                    actionChip()?.text?.toString() == "Unmaster in Jiten" &&
                    !jitenPill.isVisible
            }
            val actionPill = actionChip()!!

            transport.respond(200, jitenLookupBody(5, decks = decks))
            transport.respond(200, "{}")
            transport.respond(200, jitenLookupBody(0, decks = decks))
            actionPill.performClick()
            val eligible = decks.isEmpty()
            awaitUntil("unmastered membership applied") {
                val membership = jitenMembership()
                membership.session != null && membership.known && membership.inJiten == !eligible
            }
            assertEquals("Jiten: New", statusChip()?.text?.toString())
            assertEquals("Master in Jiten", actionChip()?.text?.toString())
            assertEquals(eligible, jitenPill.isVisible)
            assertEquals(eligible, jitenPill.isEnabled)
            assertEquals(app.getString(R.string.jiten_status_unmastered_toast), ShadowToast.getTextOfLatestToast())
            assertTrue(failures.toString(), failures.isEmpty())
        }
    }

    @Test
    fun `disconnect clears already rendered status chips and save pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        openWord("食べる")
        awaitUntil("status chip is on screen") { statusChip() != null }
        assertTrue(jitenPill.isVisible)

        runBlocking { repo.disconnect().getOrThrow() }
        awaitUntil("account change clears status controls and save pill") {
            statusChip() == null && actionChip() == null && pillHiddenDisabled()
        }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `corrupted Jiten deck preference leaves Japanese and non-Japanese pages with definitions and Anki usable`() {
        for ((lang, word, enEngine) in listOf(
            Triple("ja", "食べる", null),
            Triple("en", "eat", FakeEnEngine()),
        )) {
            resetPage()
            ui.reviews.clear()
            sp().edit().putString("jiten_deck_id", "not-an-int").commit()
            prefs.jitenShowStatus = false
            prefs.jitenShowFrequency = false
            prefs.jitenDeckIsActive = true
            prefs.sourceLang = lang
            if (enEngine != null) engines[SourceLangId.EN] = enEngine
            bindWord(word)
            awaitDefinitionsAndAnki()

            assertTrue("$lang: no Jiten save pill on a corrupted deck pref", jitenPill.visibility != View.VISIBLE)
            root.findViewById<View>(R.id.btnWordAddToAnki).performClick()
            idle()
            assertEquals(listOf(word), ui.reviews.map { it.word })
            assertTrue(failures.toString(), failures.isEmpty())
        }
    }

    @Test
    fun `stale save completion after account or deck change shows no toast and clears the pill`() {
        for (rotation in listOf("account", "deck")) {
            resetPage()
            assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining", true))
            prefs.jitenShowStatus = false
            prefs.jitenShowFrequency = false
            prefs.jitenDeckIsActive = true
            val gate = JitenGate()
            transport.respond(200, RESOLVED)
            transport.respond(200, jitenLookupBody(0))
            transport.respond(200, jitenLookupBody(0))
            transport.respond(200, "[]")
            transport.respond(200, jitenActiveDeckBody())
            transport.respondDelayed(200, ADDED, gate)
            openWord("食べる")
            val before = activeJobs()

            jitenPill.performClick()
            awaitUntil("$rotation: add request in flight") { gate.entered.isCompleted }
            assertFalse("pill blocks taps while saving", jitenPill.isEnabled)
            if (rotation == "account") {
                runBlocking { repo.disconnect().getOrThrow() }
            } else {
                val session = runBlocking { repo.session()!! }
                assertTrue(runBlocking { repo.selectDeck(session, JitenStudyDeck(11, "Other", 2)) })
            }
            awaitUntil("$rotation change hides the in-flight save pill") { pillHiddenDisabled() }
            gate.release()
            awaitNewJobsDone(before, "$rotation stale save completion")

            assertNull("$rotation: stale save must not show any outcome toast", ShadowToast.getTextOfLatestToast())
            assertFalse("$rotation: stale completion must not restore the pill", jitenPill.isEnabled)
            assertFalse("$rotation: save pill stays hidden", jitenPill.isVisible)
            assertTrue(failures.toString(), failures.isEmpty())
        }
    }

    @Test
    fun `replacement account clears rendered membership and deck selection keeps save pill hidden`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(5))
        bindWord("食べる")
        awaitUntil("mastered status hides the save pill") {
            statusChip()?.text?.toString() == "Jiten: Mastered" && pillHiddenDisabled()
        }

        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        awaitUntil("replacement account clears chips and hides save pill") {
            statusChip() == null && actionChip() == null && pillHiddenDisabled() &&
                jitenMembership().session == null
        }

        val newSession = runBlocking { repo.session()!! }
        assertTrue(runBlocking { repo.selectDeck(newSession, JitenStudyDeck(12, "Replacement", 2)) })
        idle()
        assertFalse("no membership read exists for the replacement account", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        val jobsBefore = activeJobs()
        val callsBefore = transport.calls.size
        jitenPill.performClick()
        awaitUntil("blocked stale tap settles") { scope.coroutineContext[Job]!!.children.none { it !in jobsBefore && it.isActive } }
        assertEquals(callsBefore, transport.calls.size)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `dead page does not restore save pill after stale completion`() {
        val gate = JitenGate()
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, jitenActiveDeckBody())
        transport.respondDelayed(200, ADDED, gate)
        openWord("食べる")
        val before = activeJobs()

        jitenPill.performClick()
        awaitUntil("add request in flight") { gate.entered.isCompleted }
        ui.alive = false
        gate.release()
        awaitNewJobsDone(before, "dead page stale completion")
        assertTrue(pillHiddenDisabled())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `deck selection during gated save keeps loading pill until it finishes`() {
        val gate = JitenGate()
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, jitenActiveDeckBody())
        transport.respondDelayed(200, ADDED, gate)
        openWord("食べる")
        val before = activeJobs()
        jitenPill.performClick()
        awaitUntil("add request in flight") { gate.entered.isCompleted }
        assertFalse("pill blocks taps while saving", jitenPill.isEnabled)

        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        awaitUntil("replacement account resets deck and hides save pill") { pillHiddenDisabled() }
        val newSession = runBlocking { repo.session()!! }
        assertTrue(runBlocking { repo.selectDeck(newSession, JitenStudyDeck(12, "Replacement", 2)) })
        idle()
        assertFalse(jitenPill.isVisible)

        gate.release()
        awaitNewJobsDone(before, "stale completion finished")
        assertTrue("loading state cleared", loadingCleared())
        assertFalse("stale completion must not restore the stale pill", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertNull(ShadowToast.getTextOfLatestToast())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `pill stays hidden while membership lookup is pending and shows on authoritative New`() {
        val gate = JitenGate()
        transport.respond(200, RESOLVED)
        transport.respondDelayed(200, jitenLookupBody(0), gate)
        bindWord("食べる")
        awaitUntil("membership lookup in flight") { gate.entered.isCompleted }
        awaitDefinitionsAndAnki()
        assertTrue("pill is hidden while membership is unknown", pillHiddenDisabled())

        gate.release()
        awaitUntil("authoritative New shows the pill") { pillShownEnabled() }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `pill stays hidden when membership lookup fails even with cached New state`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        val session = runBlocking { repo.session()!! }
        cache.bindOwner(session.owner)
        cache.putStates(session.owner, JitenKey(3, 0), listOf(0))
        transport.respond(200, RESOLVED)
        transport.respond(503, """{}""")
        bindWord("食べる")
        awaitDefinitionsAndAnki()
        awaitUntil("membership callback processed") { jitenMembership().session != null }

        assertEquals("Jiten: New", statusChip()?.text?.toString())
        assertNull("fallback status has no action pill", actionChip())
        assertTrue(pillHiddenDisabled())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `stale rendered pill tap after deck change writes nothing and hides`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        openWord("食べる")
        assertTrue(pillShownEnabled())
        val session = runBlocking { repo.session()!! }
        // Change the deck from a background dispatcher so the Main observer has
        // not yet repainted the rendered pill; the tap itself must reject the
        // stale binding rather than saving to the new deck.
        runBlocking {
            withContext(Dispatchers.Default) {
                repo.selectDeck(session, JitenStudyDeck(11, "Other", 2))
            }
        }
        assertTrue("rendered pill is still the stale eligible one", pillShownEnabled())
        val addCalls = wordPosts()

        jitenPill.performClick()
        awaitUntil("stale pill hides on rejected tap") { pillHiddenDisabled() }
        assertEquals(addCalls, wordPosts())
        assertNull(ShadowToast.getTextOfLatestToast())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `account switch while membership lookup is pending leaves pill hidden and writes nothing`() {
        val gate = CapturingGate()
        transport.respond(200, RESOLVED)
        transport.respondDelayed(200, jitenLookupBody(0), gate)
        bindWord("食べる")
        awaitUntil("membership lookup in flight") { gate.captured.isCompleted }
        awaitDefinitionsAndAnki()
        val attachJob = directScopeChild(requireNotNull(gate.requestJob))

        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        idle()
        gate.release()
        awaitUntil("pending membership lookup job finished") { attachJob.isCompleted }

        assertTrue(pillHiddenDisabled())
        assertEquals(0, wordPosts())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `fresh membership precheck hides pill when present and reopens callbacks for later absence`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            statusChip()?.text?.toString() == "Jiten: New" &&
                actionChip()?.text?.toString() == "Master in Jiten" &&
                pillShownEnabled()
        }
        val actionPill = actionChip()!!

        transport.respond(200, jitenLookupBody(5))
        val before = activeJobs()
        jitenPill.performClick()
        awaitUntil("fresh membership present hides the pill") { pillHiddenDisabled() }
        awaitNewJobsDone(before, "fresh membership present check")
        assertEquals(0, wordPosts())
        assertNull("no misleading save toast", ShadowToast.getTextOfLatestToast())

        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(0))
        actionPill.performClick()
        awaitUntil("later authoritative absence restores the pill") { pillShownEnabled() }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `account change during fresh membership check aborts without write`() {
        val gate = JitenGate()
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        openWord("食べる")
        transport.respondDelayed(200, jitenLookupBody(0), gate)
        val before = activeJobs()

        jitenPill.performClick()
        awaitUntil("fresh membership check in flight") { gate.entered.isCompleted }
        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        gate.release()
        awaitNewJobsDone(before, "aborted fresh membership check")

        assertTrue(pillHiddenDisabled())
        assertEquals(0, wordPosts())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `inactive deck is hidden at render and refuses a stale rendered Add`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        for (inactiveAtRender in listOf(true, false)) {
            resetPage()
            transport.respond(200, RESOLVED)
            transport.respond(200, jitenLookupBody(0))
            prefs.jitenDeckIsActive = !inactiveAtRender
            bindWord("食べる")
            awaitDefinitionsAndAnki()
            awaitUntil("inactiveAtRender=$inactiveAtRender authoritative New rendered") {
                statusChip()?.text?.toString() == "Jiten: New" &&
                    actionChip()?.text?.toString() == "Master in Jiten"
            }
            if (inactiveAtRender) {
                awaitUntil("inactive-at-render hides pill for authoritative New") { pillHiddenDisabled() }
            } else {
                awaitUntil("active page offers pill") { pillShownEnabled() }
                prefs.jitenDeckIsActive = false
            }
            val postsBefore = wordPosts()
            jitenPill.performClick()
            if (!inactiveAtRender) {
                awaitUntil("inactive-before-POST hides pill") { pillHiddenDisabled() }
            }
            idle()
            assertEquals("inactiveAtRender=$inactiveAtRender", postsBefore, wordPosts())
            assertTrue(failures.toString(), failures.isEmpty())
        }
    }

    @Test
    fun `inactive deck discovered at save time refuses save and refreshes flag`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        openWord("食べる")
        assertTrue(prefs.jitenDeckIsActive)

        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, jitenInactiveDeckBody())
        val before = activeJobs()
        jitenPill.performClick()
        awaitUntil("deck refresh hides the pill") {
            transport.calls.count { it.method == "GET" && it.url.endsWith("/srs/study-decks") } == 1 &&
                pillHiddenDisabled()
        }
        awaitNewJobsDone(before, "inactive deck discovered flow")
        assertFalse(prefs.jitenDeckIsActive)
        assertEquals(0, wordPosts())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `failed fresh precheck discards buffered callback and reopens gate`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            statusChip()?.text?.toString() == "Jiten: New" &&
                actionChip()?.text?.toString() == "Master in Jiten" &&
                pillShownEnabled()
        }
        val actionPill = actionChip()!!
        val freshGate = JitenGate()
        transport.respondDelayed(503, """{}""", freshGate)
        val before = activeJobs()
        jitenPill.performClick()
        awaitUntil("fresh membership check in flight") { freshGate.entered.isCompleted }

        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(0))
        actionPill.performClick()
        awaitUntil("buffered absence delivered during precheck") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_status_unchanged)
        }
        assertFalse("pending callback cannot restore while gated", jitenPill.isVisible)

        freshGate.release()
        awaitUntil("fresh precheck failure toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_failed)
        }
        awaitUntil("failed precheck hides pill and clears loading") {
            pillHiddenDisabled() && loadingCleared()
        }
        awaitNewJobsDone(before, "failed fresh precheck flow")
        assertFalse("stale buffered absence must not replay on failure", jitenPill.isVisible)
        assertEquals(0, wordPosts())

        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(0))
        val beforeLater = activeJobs()
        actionPill.performClick()
        awaitUntil("later valid callback restores the pill") { pillShownEnabled() }
        awaitNewJobsDone(beforeLater, "later valid callback flow")
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `word already in destination deck hides pill without POST or saved toast`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        openWord("食べる")
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, jitenKeysBody(JitenKey(3, 0)))
        val before = activeJobs()

        jitenPill.performClick()
        awaitUntil("already-in-deck hides pill") { pillHiddenDisabled() }
        awaitNewJobsDone(before, "already-in-deck flow")
        assertEquals(0, wordPosts())
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks") })
        assertNull("no misleading saved toast", ShadowToast.getTextOfLatestToast())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `word keys preflight failure leaves Save eligible and callbacks usable`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            statusChip()?.text?.toString() == "Jiten: New" &&
                actionChip()?.text?.toString() == "Master in Jiten" &&
                pillShownEnabled()
        }
        val actionPill = actionChip()!!
        transport.respond(200, jitenLookupBody(0))
        transport.respond(503, """{}""")

        jitenPill.performClick()
        awaitUntil("preflight failure toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_failed)
        }
        awaitUntil("preflight failure leaves pill eligible") { pillShownEnabled() }
        assertEquals(0, wordPosts())

        // Callback gate reopened: an action invalidation hides the pill and
        // its authoritative absence read-back restores it.
        val readBackGate = JitenGate()
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respondDelayed(200, jitenLookupBody(0), readBackGate)
        val before = activeJobs()
        actionPill.performClick()
        awaitUntil("action read-back held") { readBackGate.entered.isCompleted }
        assertFalse("callback gate is open after preflight failure", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        readBackGate.release()
        awaitUntil("absence callback restores pill") { pillShownEnabled() }
        awaitNewJobsDone(before, "preflight recovery callback flow")
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `ambiguous Add failure cannot revive save pill or allow retry despite late status callback`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        bindWord("食べる")
        awaitUntil("New offers Master and save pill") {
            statusChip()?.text?.toString() == "Jiten: New" &&
                actionChip()?.text?.toString() == "Master in Jiten" &&
                pillShownEnabled()
        }
        val actionPill = actionChip()!!

        val addGate = JitenGate()
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, jitenActiveDeckBody())
        transport.respondDelayed(500, """{}""", addGate)
        val before = activeJobs()
        jitenPill.performClick()
        awaitUntil("add request in flight") { addGate.entered.isCompleted }

        val readBackGate = JitenGate()
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respondDelayed(200, jitenLookupBody(0), readBackGate)
        actionPill.performClick()
        awaitUntil("status read-back held") { readBackGate.entered.isCompleted }
        assertTrue(pillHiddenDisabled())

        addGate.release()
        awaitUntil("ambiguous Add failure toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_failed)
        }
        awaitUntil("ambiguous failure hides pill and clears loading") {
            pillHiddenDisabled() && loadingCleared()
        }
        assertEquals(1, wordPosts())

        readBackGate.release()
        awaitUntil("held status read-back delivered") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_status_unchanged)
        }
        awaitNewJobsDone(before, "ambiguous Add and status flows")
        assertFalse("stale absence callback must not restore Save", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        val addCalls = wordPosts()
        assertEquals(1, addCalls)

        val jobsBefore = activeJobs()
        val callsBefore = transport.calls.size
        jitenPill.performClick()
        awaitUntil("blocked retry settled") { scope.coroutineContext[Job]!!.children.none { it !in jobsBefore && it.isActive } }
        assertEquals(callsBefore, transport.calls.size)
        assertEquals(addCalls, wordPosts())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `definite Add rejection restores pill with callback before, after, or without a status action`() {
        for (order in CallbackOrder.values()) {
            resetPage()
            prefs.jitenShowStatus = true
            prefs.jitenShowFrequency = false
            transport.respond(200, RESOLVED)
            transport.respond(200, jitenLookupBody(0))
            bindWord("食べる")
            awaitUntil("New offers Master and save pill") {
                statusChip()?.text?.toString() == "Jiten: New" &&
                    actionChip()?.text?.toString() == "Master in Jiten" &&
                    pillShownEnabled()
            }
            val actionPill = actionChip()!!

            val addGate = JitenGate()
            transport.respond(200, jitenLookupBody(0))
            transport.respond(200, "[]")
            transport.respond(200, jitenActiveDeckBody())
            transport.respondDelayed(404, """{}""", addGate)
            val before = activeJobs()
            val postsBefore = wordPosts()
            jitenPill.performClick()
            awaitUntil("add request in flight") { addGate.entered.isCompleted }

            if (order == CallbackOrder.NONE) {
                addGate.release()
                awaitUntil("deck missing toast") {
                    ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_deck_missing)
                }
                awaitUntil("no-callback rejection restores eligible pill") {
                    pillShownEnabled() && loadingCleared()
                }
            } else {
                val readBackGate = JitenGate()
                transport.respond(200, jitenLookupBody(0))
                transport.respond(200, """{"success":true}""")
                transport.respondDelayed(200, jitenLookupBody(0), readBackGate)
                actionPill.performClick()
                awaitUntil("status read-back held") { readBackGate.entered.isCompleted }
                assertFalse(jitenPill.isVisible)
                assertFalse(jitenPill.isEnabled)

                if (order == CallbackOrder.AFTER_OUTCOME) {
                    addGate.release()
                    awaitUntil("deck missing toast") {
                        ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_deck_missing)
                    }
                    awaitUntil("definitive rejection cleans up while callback held") {
                        pillHiddenDisabled() && loadingCleared()
                    }
                    readBackGate.release()
                    awaitUntil("held status read-back delivered") {
                        ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_status_unchanged)
                    }
                } else {
                    readBackGate.release()
                    awaitUntil("buffered absence delivered while Add pending") {
                        ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_status_unchanged)
                    }
                    assertFalse("pending callback cannot restore before outcome", jitenPill.isVisible)
                    assertFalse(jitenPill.isEnabled)
                    addGate.release()
                    awaitUntil("deck missing toast") {
                        ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_save_deck_missing)
                    }
                }
                awaitUntil("absence callback after rejection restores pill") { pillShownEnabled() }
            }
            awaitNewJobsDone(before, "definitive rejection flow$order")
            assertEquals(postsBefore + 1, wordPosts())
            assertTrue(failures.toString(), failures.isEmpty())
        }
    }

    @Test
    fun `mastering with failed read-back hides save pill and blocks add`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        bindWord("食べる")
        awaitUntil("New status offers Master and save pill") {
            statusChip()?.text?.toString() == "Jiten: New" &&
                actionChip()?.text?.toString() == "Master in Jiten" &&
                pillShownEnabled()
        }
        val actionPill = actionChip()!!
        val writeGate = JitenGate()
        transport.respond(200, jitenLookupBody(0))
        transport.respondDelayed(200, """{"success":true}""", writeGate)
        // Incomplete/deckless read-back: write succeeded, membership unknown.
        transport.respond(200, """{"result":[[0]]}""")
        val before = activeJobs()

        actionPill.performClick()
        awaitUntil("master write in flight") { writeGate.entered.isCompleted }
        assertTrue("membership is unknown during the action", pillHiddenDisabled())

        writeGate.release()
        awaitUntil("failed read-back removes action and keeps pill hidden") {
            actionChip() == null && pillHiddenDisabled()
        }
        awaitNewJobsDone(before, "failed read-back action flow")
        val addCalls = wordPosts()
        assertEquals(0, addCalls)
        val jobsBefore = activeJobs()
        val callsBefore = transport.calls.size
        jitenPill.performClick()
        awaitUntil("blocked add tap settled") { scope.coroutineContext[Job]!!.children.none { it !in jobsBefore && it.isActive } }
        assertEquals(callsBefore, transport.calls.size)
        assertEquals(addCalls, wordPosts())
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `non-authoritative no-op status update does not unhide save pill`() {
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = false
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(5))
        bindWord("食べる")
        awaitUntil("Mastered offers Unmaster and hides pill") {
            statusChip()?.text?.toString() == "Jiten: Mastered" &&
                actionChip()?.text?.toString() == "Unmaster in Jiten" &&
                !jitenPill.isVisible
        }
        val actionPill = actionChip()!!
        // Live re-check now says New, so Unmaster is a no-op with a cached-state
        // (non-authoritative) update.
        transport.respond(200, jitenLookupBody(0))
        val before = activeJobs()

        actionPill.performClick()
        awaitUntil("status becomes New with Master action") {
            statusChip()?.text?.toString() == "Jiten: New" &&
                actionPill.text.toString() == "Master in Jiten"
        }
        awaitNewJobsDone(before, "non-authoritative action flow")
        assertFalse("non-authoritative update must not claim absent", jitenPill.isVisible)
        assertFalse(jitenPill.isEnabled)
        assertFalse(jitenMembership().known)
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test
    fun `current save shows its toast and hides the pill once the word is in Jiten`() {
        transport.respond(200, RESOLVED)
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, "[]")
        transport.respond(200, jitenActiveDeckBody())
        transport.respond(200, ADDED)
        openWord("食べる")
        val before = activeJobs()

        jitenPill.performClick()
        awaitUntil("save success toast") {
            ShadowToast.getTextOfLatestToast() == app.getString(R.string.jiten_saved_word)
        }
        assertEquals(1, transport.calls.count { it.method == "GET" && it.url.endsWith("/srs/study-decks") })
        assertEquals(1, wordPosts())
        awaitUntil("save completion hides the pill and clears loading") {
            pillHiddenDisabled() && loadingCleared()
        }
        awaitNewJobsDone(before, "current save flow")
        assertTrue(failures.toString(), failures.isEmpty())
    }
}
