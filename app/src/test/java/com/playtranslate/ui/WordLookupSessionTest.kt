package com.playtranslate.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.Looper
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.MainActivity
import com.playtranslate.OcrManager
import com.playtranslate.Prefs
import com.playtranslate.WordMarkerStyle
import com.playtranslate.audio.FakeSpeech
import com.playtranslate.audio.AudioRequest
import com.playtranslate.R
import com.playtranslate.displaySizePx
import com.playtranslate.jiten.JitenSession
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.jitenDisplayedWordIdentity
import com.playtranslate.model.DictionaryEntry
import com.playtranslate.model.Headword
import com.playtranslate.model.headwordDisplay
import com.playtranslate.model.selectHeadword
import com.playtranslate.language.SourceLangId
import com.playtranslate.language.TokenSpan
import com.playtranslate.overlay.OverlayHost
import com.playtranslate.overlay.OwnWindows
import com.playtranslate.overlayThemedContext
import com.playtranslate.themeColor
import com.playtranslate.translation.FakeCompleterBackend
import com.playtranslate.translation.TranslationBackendRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowInputDevice
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

/**
 * A capture's Definitions presentation ([WordLookupSession]) on its own, with
 * the boxes view it drives and the card's real windows: one line ("hello
 * world"), two words. The boxes land once the tokens are in; every tap is
 * judged in one place (a word opens or moves the card, a word whose card is
 * up closes it, a tap off every word closes a card and is the host's with
 * none); a card that ends by its own means ends the presentation, one the
 * session closes does not; Back closes a card and is the host's with none;
 * the controller lights, moves and selects, and with a controller attached
 * the card takes it, its cursor on its first row when A opened it, until B
 * closes the card and hands it back to the boxes. A card cites the capture's
 * frame whether it came with the lines or after the card opened.
 */
@RunWith(RobolectricTestRunner::class)
class WordLookupSessionTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val host = OverlayHost(ctx, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
    private val wm = OwnWindows.manager(ctx)!!
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val view = WordBoxesView(overlayThemedContext(ctx))
    private var ended = 0
    private val settled = mutableListOf<Boolean>()

    /** Whether the host keeps the presentation through a page the card
     *  opened, and how often it was asked. */
    private var keepsForPage = false
    private var pagesOpened = 0
    private var tokenizer: suspend (String) -> List<TokenSpan> = { text ->
        text.split(' ').filter { it.isNotEmpty() }.map { TokenSpan(it, it) }
    }

    /** Built on first use, so a test can attach a controller first. */
    private val session by lazy {
        WordLookupSession(
            kit = LookupLensKit.overGame(
                context = ctx,
                displayCtx = ctx,
                wm = wm,
                overlayHost = host,
                displayId = Display.DEFAULT_DISPLAY,
            ),
            density = ctx.resources.displayMetrics.density,
            view = view,
            scope = scope,
            tokenize = { tokenizer(it) },
            onEnded = { ended++ },
            onBoxesSettled = { settled += it },
            onPageOpened = { pagesOpened++; keepsForPage },
        )
    }

    /** One line, "hello world", 20 px a character from x = 100 at y 300..330:
     *  "hello" 100..200, "world" 220..320. */
    private val helloWorld = line("hello world", 300, (0 until 11).map { 100 + it * 20 })

    private fun line(text: String, top: Int, lefts: List<Int>) = OcrManager.OcrLine(
        text = text,
        bounds = Rect(lefts.first(), top, lefts.last() + 20, top + 30),
        symbols = text.mapIndexedNotNull { i, ch ->
            if (ch == ' ') null
            else OcrManager.SymbolBox(ch.toString(), Rect(lefts[i], top, lefts[i] + 20, top + 30), i)
        },
    )

    @After fun tearDown() {
        MainActivity.isInForeground = false
        session.release()
        scope.cancel()
        host.removeAll()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        FakeSpeech.uninstall()
        Prefs(ctx).autoPlayWords = false
    }

    // ── harness ──────────────────────────────────────────────────────────

    private fun <T> Any.field(name: String): T {
        @Suppress("UNCHECKED_CAST")
        return javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this) as T
    }

    /** The box whose card is up. */
    private fun selected(): Int? = session.field("selected")

    /** The box the spotlight and glow are on. */
    private fun highlighted(): Int? = view.field("highlighted")

    private fun cursor(): Int? = session.field("cursor")

    /** The words whose outlines are drawn. */
    private fun outlined(): List<String> = view.outlinedBoxes.map { it.surface }

    private fun lens(): MagnifierLens = session.field("magnifier")

    private fun lookup(): DragLookupController = session.field("lookup")

    /** Wait out the tokenization on the background dispatcher. */
    private fun settle() {
        val deadline = System.currentTimeMillis() + 3000
        while (session.pending && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun load(vararg lines: OcrManager.OcrLine) {
        session.load(lines.toList(), null, 0L)
        settle()
    }

    private fun press(code: Int) {
        session.onKey(KeyEvent(KeyEvent.ACTION_DOWN, code))
        session.onKey(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** The card up and sticky on the word, as the lookup leaves it (the
     *  lookup itself does not complete here). */
    private fun cardUp(): MagnifierLens {
        val lens = lens()
        val screen = ctx.displaySizePx()
        assertTrue(lens.show(150, 300, screen.x, screen.y, anchorHeight = 30))
        assertTrue(lens.makeInteractive())
        return lens
    }

    // ── boxes ────────────────────────────────────────────────────────────

    @Test fun `a session is pending until its first load lands`() {
        assertTrue("nothing boxed yet", session.pending)
        assertFalse(session.hasBoxes)

        load(helloWorld)

        assertFalse(session.pending)
        assertTrue(session.hasBoxes)
    }

    @Test fun `the boxes land once the tokens are in, one per word`() {
        session.load(listOf(helloWorld), null, 0L)
        assertTrue("tokenizing", session.pending)
        assertFalse(session.hasBoxes)

        settle()

        assertFalse(session.pending)
        assertEquals(listOf("hello", "world"), view.shownBoxes.map { it.surface })
        assertEquals(listOf(true), settled)
    }

    @Test fun `a tokenizer that fails lands no boxes and says so`() {
        tokenizer = { throw IllegalStateException("no dictionary") }
        load(helloWorld)
        assertFalse(session.hasBoxes)
        assertEquals(listOf(false), settled)
    }

    @Test fun `a session released while it tokenizes never paints`() {
        val gate = CompletableDeferred<Unit>()
        tokenizer = { text -> gate.await(); listOf(TokenSpan(text, text)) }
        session.load(listOf(helloWorld), null, 0L)
        shadowOf(Looper.getMainLooper()).idle()

        session.release()
        gate.complete(Unit)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))

        assertTrue(view.shownBoxes.isEmpty())
        assertTrue(settled.isEmpty())
    }

    @Test fun `a reload of the same lines keeps the card on its word`() {
        load(helloWorld)
        session.onTapAt(260f, 315f)

        load(helloWorld)

        assertEquals(1, selected())
        assertEquals("and its word is still the only one outlined", listOf("world"), outlined())
        assertEquals(0, ended)
    }

    @Test fun `a reload that puts another word where the card's word was closes the card, and the presentation goes on`() {
        load(helloWorld)
        session.onTapAt(260f, 315f)
        val lens = cardUp()
        assertEquals(1, selected())

        // The same frame read again, differently.
        load(line("world hello", 300, (0 until 11).map { 100 + it * 20 }))

        assertNull("the box at the card's index is another word's", selected())
        assertNull(highlighted())
        assertFalse("the card is gone", lens.isInteractive)
        assertEquals("every word of the new read is outlined", listOf("world", "hello"), outlined())
        assertEquals("closed by the session, so the presentation goes on", 0, ended)
        assertTrue("and a tap picks a word of the new read", session.onTapAt(150f, 315f))
        assertEquals(0, selected())
    }

    @Test fun `a reload with no box left at the card's place closes the card`() {
        load(helloWorld)
        session.onTapAt(260f, 315f)
        val lens = cardUp()

        load(line("hello", 300, (0 until 5).map { 100 + it * 20 }))

        assertNull(selected())
        assertFalse("the card is gone, not left up with no word", lens.isInteractive)
        assertEquals(listOf("hello"), outlined())
        assertEquals(0, ended)
    }

    // ── taps ─────────────────────────────────────────────────────────────

    @Test fun `a tap on a word lights its box and opens its card there`() {
        load(helloWorld)
        assertNull("nothing lit before a word is picked", highlighted())

        assertTrue(session.onTapAt(150f, 315f))

        assertEquals(0, selected())
        assertEquals(0, highlighted())
        assertTrue(session.hasCard)
    }

    @Test fun `a tap on no word with no card up is the host's`() {
        load(helloWorld)
        assertFalse(session.onTapAt(600f, 600f))
        assertNull(selected())
        assertEquals(0, ended)
    }

    @Test fun `a tap a little outside a word picks it, and one farther off is the host's`() {
        load(helloWorld)
        val density = ctx.resources.displayMetrics.density
        // "hello"'s box ends at y = 333; 20dp below it is inside the buffer.
        assertTrue(session.onTapAt(150f, 333f + 20 * density))
        assertEquals(0, selected())

        assertTrue("that closes the card", session.onTapAt(150f, 333f + 20 * density))
        assertNull(selected())

        assertFalse("past the buffer, with no card up", session.onTapAt(150f, 333f + 30 * density))
    }

    @Test fun `with a card up, a tap on no word closes only the card`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)

        assertTrue(session.onTapAt(600f, 600f))

        assertNull("the word is cleared", selected())
        assertNull("with no controller cursor, nothing stays lit", highlighted())
        assertTrue("the boxes stay", session.hasBoxes)
        assertEquals(0, ended)
    }

    @Test fun `with a card up, a tap on its own word closes the card`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)

        assertTrue(session.onTapAt(150f, 315f))

        assertNull(selected())
        assertEquals(0, ended)
    }

    @Test fun `with a card up, a tap on another word moves the card to it`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)

        session.onTapAt(260f, 315f)

        assertEquals(1, selected())
        assertEquals(1, highlighted())
        assertEquals(0, ended)
    }

    @Test fun `the card's off-card hook is a tap that moves the card and then closes it`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)

        lens().onOffCardDown!!.invoke(260f, 315f)
        assertEquals(1, selected())

        lens().onOffCardDown!!.invoke(600f, 600f)
        assertNull(selected())
        assertEquals(0, ended)
    }

    // ── outlines ─────────────────────────────────────────────────────────

    @Test fun `with a card up only its word is outlined, the outline moving with the card, and every word again once it closes`() {
        load(helloWorld)
        assertEquals("every word, before one is picked", listOf("hello", "world"), outlined())

        session.onTapAt(150f, 315f)
        assertEquals(listOf("hello"), outlined())

        assertTrue("a word whose outline is hidden still takes a tap", session.onTapAt(260f, 315f))
        assertEquals(listOf("world"), outlined())

        session.onTapAt(600f, 600f)
        assertEquals(listOf("hello", "world"), outlined())
    }

    @Test fun `the controller cursor on a word, with no card up, hides no outline`() {
        load(helloWorld)

        press(KeyEvent.KEYCODE_DPAD_RIGHT)

        assertEquals(0, highlighted())
        assertEquals(listOf("hello", "world"), outlined())
    }

    @Test fun `a cursor moved off the word whose card is up is outlined with it, and no other word`() {
        // Two rows of two words; the card on "bb", at the first row's end.
        load(
            line("aa bb", 300, listOf(100, 120, 0, 600, 620)),
            line("cc dd", 340, listOf(160, 180, 0, 700, 720)),
        )
        session.onTapAt(610f, 315f)
        assertEquals(1, selected())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("the first press starts on the card's word", listOf("bb"), outlined())

        press(KeyEvent.KEYCODE_DPAD_LEFT)

        assertEquals(0, cursor())
        assertEquals("the card stays on its word", 1, selected())
        assertEquals(listOf("aa", "bb"), outlined())

        press(KeyEvent.KEYCODE_BUTTON_A)
        assertEquals("the card moved to the cursor's word", 0, selected())
        assertEquals(listOf("aa"), outlined())
    }

    @Test fun `on two screens a word's card leaves the app's page to the capture`() {
        // The app in front on a second screen, where a drag's lookup sends
        // its sentence to the page.
        ShadowDisplayManager.addDisplay("w640dp-h480dp")
        MainActivity.isInForeground = true
        Prefs(ctx).sourceLang = "en"
        load(helloWorld)

        session.onTapAt(150f, 315f)
        val deadline = System.currentTimeMillis() + 3000
        while (!lens().isInteractive && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }

        assertTrue("the card came up", lens().isInteractive)
        val app = shadowOf(ctx as Application)
        val started = generateSequence { app.nextStartedActivity }.map { it.action }.toList()
        assertFalse(started.toString(), MainActivity.ACTION_DRAG_SENTENCE in started)
        assertEquals(0, ended)
    }

    // ── the card's explain button ────────────────────────────────────────
    //
    // This card's owner is the drag lookup, the one lens owner with no Ask
    // section behind it: it says what a row's question is about (the
    // sentence its lookup cut out of the line's group) and raises the
    // "needs an AI model" alert itself.

    @Test fun `with the Words setting on, a word's card speaks the word as it comes up, and with it off says nothing`() {
        val speech = FakeSpeech().also { it.install() }
        cardOnHello()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("off until the user turns it on", speech.played.isEmpty())

        // The card closed, the setting on, and the same word tapped again.
        session.onTapAt(150f, 315f)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("precondition: a tap on the card's own word closed it", lens().isInteractive)
        Prefs(ctx).autoPlayWords = true
        cardOnHello()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            "the lookup's release path, which the drag lens shares",
            listOf(Triple("hello", AudioRequest.Kind.WORD, SourceLangId.EN)),
            speech.played.map { Triple(it.surface, it.kind, it.lang) },
        )
    }

    /** The card up on "hello" by the real lookup, its row laid out. */
    private fun cardOnHello(): DefRow.Word {
        Prefs(ctx).sourceLang = "en"
        load(helloWorld)
        session.onTapAt(150f, 315f)
        awaitCard()
        return lens().shownRowsForTest().filterIsInstance<DefRow.Word>().first()
    }

    /** Wait out the real lookup until its card is up and sticky. */
    private fun awaitCard() {
        val deadline = System.currentTimeMillis() + 3000
        while (!lens().isInteractive && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("precondition: the card came up", lens().isInteractive)
    }

    private fun alertTexts(): List<String> {
        fun texts(v: View): List<String> = when (v) {
            is TextView -> listOf(v.text.toString())
            is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
            else -> emptyList()
        }
        return host.field<List<OverlayHost.OverlayHandle>>("overlayWindows").flatMap { texts(it.view) }
    }

    private fun alertButton(text: String): View {
        fun find(v: View): View? = when {
            v is android.widget.Button && v.text.toString() == text -> v
            v is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) }
            else -> null
        }
        return host.field<List<OverlayHost.OverlayHandle>>("overlayWindows").firstNotNullOf { find(it.view) }
    }

    @Test fun `a word's card has the explain button, and its question is about the sentence the word was found in`() {
        val llm = FakeCompleterBackend(id = "lookup-test-llm", priority = 0, displayName = "Test LLM")
        TranslationBackendRegistry.addOnlineBackend(llm)
        try {
            val row = cardOnHello()
            assertEquals(DefRow.Explain(), row.explain)

            lens().tapRowForTest(row.id, DefAction.EXPLAIN)
            shadowOf(Looper.getMainLooper()).idle()

            val user = requireNotNull(llm.lastPrompt).second
            assertTrue("the word as the card heads it: $user", user.contains("\"${row.data.word}\""))
            assertTrue("in the line it was tapped in: $user", user.contains("hello world"))
            assertTrue("the card stays for its answer", lens().isInteractive)
        } finally {
            TranslationBackendRegistry.removeOnlineBackend(llm.id)
        }
    }

    @Test fun `with no AI model the card's explain button closes the card and raises the alert over the game`() {
        assertFalse("precondition: nothing here could answer", TranslationBackendRegistry.hasCompleter())
        val row = cardOnHello()
        assertFalse("precondition: no alert yet", ctx.getString(R.string.ask_no_llm_title) in alertTexts())

        lens().tapRowForTest(row.id, DefAction.EXPLAIN)
        shadowOf(Looper.getMainLooper()).idle()

        assertNull("the card's window is gone: it must never stand over the alert", lens().rootViewForTest())
        // The card went by its own means, so the presentation ends with it,
        // as when the card opens a page or is touched away.
        assertEquals(1, ended)
        val texts = alertTexts()
        assertTrue("the alert the Ask section raises: $texts", ctx.getString(R.string.ask_no_llm_title) in texts)
        // Its button in the accent and the accent's text colour, as the alert
        // resolves its own colours: the card hands it the service's context,
        // whose theme has none of the app's.
        val button = alertButton(ctx.getString(R.string.ask_no_llm_open_services)) as android.widget.Button
        val themed = overlayThemedContext(ctx)
        // A zero fill is drawn as no fill at all, a transparent colour.
        val fill = when (val bg = button.background) {
            is android.graphics.drawable.GradientDrawable -> bg.color!!.defaultColor
            is android.graphics.drawable.ColorDrawable -> bg.color
            else -> error("unexpected background $bg")
        }
        assertEquals(
            themed.themeColor(R.attr.ptAccent) to themed.themeColor(R.attr.ptAccentOn),
            fill to button.currentTextColor,
        )

        // Its button opens Translation services, as a new task: there is no
        // activity of ours under an over-game card to start it from.
        alertButton(ctx.getString(R.string.ask_no_llm_open_services)).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val started = shadowOf(ctx as Application).nextStartedActivity
        assertEquals(TranslationServicesActivity::class.java.name, started?.component?.className)
        assertTrue(
            "a new task",
            started!!.flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK != 0,
        )
    }

    // ── the frame a card cites ───────────────────────────────────────────

    /** The frame the card's pages and Anki note read at tap time. */
    private fun cardFrame(): Pair<String?, Long?> =
        lookup().field<String?>("screenshotPath") to lookup().field<Long?>("dragCapturedAtMs")

    @Test fun `a card opened before the frame arrives cites it once it does`() {
        // The boxes go up with the read; the frame comes with the result.
        load(helloWorld)
        session.onTapAt(150f, 315f)
        assertTrue(session.hasCard)

        session.setFrame("/screenshots/capture.jpg", 1_234L)

        assertEquals("/screenshots/capture.jpg" to 1_234L, cardFrame())
    }

    @Test fun `a frame given with the lines reaches a card opened later`() {
        session.load(listOf(helloWorld), "/screenshots/capture.jpg", 1_234L)
        settle()

        session.onTapAt(150f, 315f)

        assertEquals("/screenshots/capture.jpg" to 1_234L, cardFrame())
    }

    // ── the card's end ───────────────────────────────────────────────────

    @Test fun `a card that ends by its own means ends the presentation`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)

        // What a card's own end reports: a page it opened, an Activity, a
        // touch outside its window.
        lookup().onSettled!!.invoke()

        assertEquals(1, ended)
    }

    // The card's own action closes it before what it opens is up
    // ([DragLookupController.onLaunching]'s bracket): its end waits there.

    /** The card's action closes it and puts [kind] up, or nothing with
     *  null, as the lens's actions report it. */
    private fun cardLaunches(kind: SourceLensActions.LaunchKind?) {
        lookup().onLaunching!!.invoke(true)
        lookup().onSettled!!.invoke()
        assertEquals("nothing ends before the action says what it put up", 0, ended)
        kind?.let { lookup().onLaunched!!.invoke(it) }
        lookup().onLaunching!!.invoke(false)
    }

    // Mutations: the presentation ends as the card goes, before the page
    // is up; it ends at the action's return, the page kept or not; the
    // card's word stays selected, and the boxes come back with one outline.
    @Test fun `a card that goes for a page its host steps aside for leaves the presentation up, no word selected`() {
        keepsForPage = true
        load(helloWorld)
        session.onTapAt(150f, 315f)

        cardLaunches(SourceLensActions.LaunchKind.Page)

        assertEquals(1, pagesOpened)
        assertEquals("the presentation goes on", 0, ended)
        assertNull(selected())
        assertEquals("every word is outlined again", listOf("hello", "world"), outlined())
        assertTrue("and takes the next tap", session.onTapAt(270f, 315f))
        assertEquals(1, selected())
    }

    // Mutation: a page ends nothing whoever hosts the card, and a host
    // that does not step aside is left with its boxes over the page.
    @Test fun `a page its host does not step aside for ends the presentation`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)

        cardLaunches(SourceLensActions.LaunchKind.Page)

        assertEquals(1, pagesOpened)
        assertEquals(1, ended)
    }

    // Mutations: an Activity is taken for a page, and the host is asked to
    // step aside for a screen that never brings it back; the end held for
    // the launch is dropped, and the boxes stay over the Activity.
    @Test fun `a card that goes for an Activity ends the presentation, whatever the host does for a page`() {
        keepsForPage = true
        load(helloWorld)
        session.onTapAt(150f, 315f)

        cardLaunches(SourceLensActions.LaunchKind.Anki)

        assertEquals("no page was opened", 0, pagesOpened)
        assertEquals(1, ended)
        // The end is no longer held: a page reported later (a held
        // one-tap's editor) is not taken for this card's.
        lookup().onLaunched!!.invoke(SourceLensActions.LaunchKind.Page)
        assertEquals(0, pagesOpened)
    }

    // Mutation: an action that closed the card and put nothing up leaves
    // the presentation up with a word selected and no card.
    @Test fun `a card closed by an action that put nothing up ends the presentation`() {
        keepsForPage = true
        load(helloWorld)
        session.onTapAt(150f, 315f)

        cardLaunches(null)

        assertEquals(1, ended)
    }

    // An action that returns with the card still up (a row with no
    // sentence to open). Mutations: its return ends the presentation; the
    // bracket stays open, and the card's next end by its own means is held
    // for ever.
    @Test fun `an action that leaves the card up ends nothing, and the card's own end after it still ends the presentation`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)

        lookup().onLaunching!!.invoke(true)
        lookup().onLaunching!!.invoke(false)

        assertEquals(0, ended)
        assertEquals(0, selected())
        lookup().onSettled!!.invoke()
        assertEquals(1, ended)
    }

    // A held one-tap's editor, opened late for a card type that needs
    // mapping: the card went long before, outside any bracket. Mutation:
    // the late page is taken for this card's, and the host steps aside
    // for it with a presentation that has already ended.
    @Test fun `a page reported with no end held is not the card's`() {
        keepsForPage = true
        load(helloWorld)
        session.onTapAt(150f, 315f)
        lookup().onSettled!!.invoke()
        assertEquals(1, ended)

        lookup().onLaunched!!.invoke(SourceLensActions.LaunchKind.Page)

        assertEquals(0, pagesOpened)
        assertEquals(1, ended)
    }

    @Test fun `a card the session closes ends nothing`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)

        session.closeCard()

        assertNull(selected())
        assertEquals(0, ended)
    }

    @Test fun `with no card up a card's end changes nothing`() {
        load(helloWorld)
        lookup().onSettled!!.invoke()
        assertEquals(0, ended)
    }

    @Test fun `Back with a card up closes only the card, and with none it is the host's`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)
        val lens = cardUp()

        assertTrue(session.onBack())

        assertNull("the card's word is cleared", selected())
        assertNull("and no longer lit", highlighted())
        assertEquals("every word is outlined again", listOf("hello", "world"), outlined())
        assertFalse("the card is gone", lens.isInteractive)
        assertFalse("with none, Back is the host's", session.onBack())
        assertEquals(0, ended)
    }

    // ── the controller ───────────────────────────────────────────────────

    @Test fun `keys the cursor does not drive pass on, and a driven key's release moves nothing`() {
        load(helloWorld)
        assertFalse(session.onKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
        assertFalse("Back is the host's", session.onKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B)))

        assertTrue(session.onKey(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT)))

        assertNull(cursor())
    }

    @Test fun `the first controller press lights the first word, the D-pad moves the light, A opens the lit word`() {
        load(helloWorld)

        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("the first press puts the cursor on the first word", 0, cursor())
        assertEquals("and lights it", 0, highlighted())
        assertNull("and opens nothing", selected())

        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(1, cursor())
        assertEquals(1, highlighted())

        press(KeyEvent.KEYCODE_BUTTON_A)
        assertEquals(1, selected())
    }

    @Test fun `with a card up the first controller press starts on its word, and the light leaves it with the cursor`() {
        load(helloWorld)
        session.onTapAt(260f, 315f)

        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("on the card's word, not the first word", 1, cursor())
        assertEquals(1, highlighted())

        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals(0, highlighted())
        assertEquals("the card stays on its word", 1, selected())
    }

    @Test fun `a tap moves the controller cursor to the word it opens, and A closing that card leaves it lit`() {
        load(helloWorld)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(0, cursor())

        session.onTapAt(260f, 315f)
        assertEquals(1, selected())
        assertEquals("the cursor follows the tap", 1, cursor())
        assertEquals(1, highlighted())

        press(KeyEvent.KEYCODE_BUTTON_A)
        assertNull("A on the card's word closes it", selected())
        assertEquals("the cursor's word stays lit", 1, highlighted())
    }

    @Test fun `right on the controller stays on the row, past a nearer word on the next row, and stops at its end`() {
        // "aa" at 100..140 and "bb" far along the same line at 600..640; on
        // the next line, "cc" just below "aa" at 160..200, and "dd" past the
        // first row's end at 700..740.
        load(
            line("aa bb", 300, listOf(100, 120, 0, 600, 620)),
            line("cc dd", 340, listOf(160, 180, 0, 700, 720)),
        )
        assertEquals(4, view.shownBoxes.size)

        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("the first press puts the cursor on the first word", 0, cursor())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("along the row to bb, not down to cc", 1, cursor())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("the row ends at bb, though dd lies further right a row down", 1, cursor())
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("down crosses to the next row", 3, cursor())
    }

    @Test fun `with no controller attached, A on the word whose card is up closes it, and A on another word moves the card there`() {
        load(helloWorld)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_BUTTON_A)
        assertEquals(0, selected())

        press(KeyEvent.KEYCODE_BUTTON_A)
        assertNull("A on its own word closes the card", selected())

        press(KeyEvent.KEYCODE_BUTTON_A)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_BUTTON_A)
        assertEquals("the card moved to the cursor's word", 1, selected())
        assertEquals(0, ended)
    }

    /** A gamepad attached, as a handheld's built-in controls are. */
    private fun controllerAttached() {
        val pad = ShadowInputDevice.makeInputDeviceNamed("pad")
        ReflectionHelpers.setField(pad, "mId", 42)
        ReflectionHelpers.setField(pad, "mSources", InputDevice.SOURCE_GAMEPAD)
        shadowOf(ctx.getSystemService(InputManager::class.java)).addInputDevice(pad)
    }

    /** With a controller attached, A on "hello": its card up by the real
     *  lookup. */
    private fun cardByController() {
        controllerAttached()
        Prefs(ctx).sourceLang = "en"
        load(helloWorld)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_BUTTON_A)
        awaitCard()
    }

    /** B on the card's own window, where the keys go while it holds them. */
    private fun pressBOnCard() {
        val window = requireNotNull(lens().rootViewForTest())
        window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B))
        window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_B))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `with a controller attached, the card A opens takes the controller, its cursor on its first row`() {
        cardByController()

        assertTrue("the card holds the controller", lens().isConsumingController)
        lens().layoutRowsForTest(ROW_CSS_PX)
        val first = lens().navRowsForTest().first()
        assertEquals("the next A opens the word", first to DefAction.OPEN, lens().cursorForTest())
    }

    @Test fun `a card a tap opens takes the controller too, its cursor waiting for the first press`() {
        controllerAttached()
        cardOnHello()

        assertTrue(lens().isConsumingController)
        lens().layoutRowsForTest(ROW_CSS_PX)
        assertNull(lens().cursorForTest())
    }

    @Test fun `B on the card closes the card alone, and the boxes have the controller again on the same word`() {
        cardByController()

        pressBOnCard()

        assertFalse("the card is gone", lens().isInteractive)
        assertNull("its word is no longer selected", selected())
        assertEquals("the presentation goes on", 0, ended)
        assertTrue("the boxes stay", session.hasBoxes)
        assertEquals("the cursor is on the word it was on", 0, cursor())
        assertEquals("and lit", 0, highlighted())
        assertEquals("among every word's outline again", listOf("hello", "world"), outlined())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("the D-pad moves it on from there", 1, cursor())
        assertFalse("with no card up, Back is the host's", session.onBack())
    }

    // ── a host whose picture moves, and a word known before the read ─────

    /** [helloWorld] moved by ([dx], [dy]): the same line, shown elsewhere. */
    private fun moved(dx: Int, dy: Int) = line("hello world", 300 + dy, (0 until 11).map { 100 + dx + it * 20 })

    @Test fun `the same lines moved on screen are boxed where they are now, at once, without tokenizing again`() {
        var tokenized = 0
        tokenizer = { text -> tokenized++; text.split(' ').filter { it.isNotEmpty() }.map { TokenSpan(it, it) } }
        load(helloWorld)
        assertEquals(1, tokenized)
        settled.clear()

        assertTrue(session.relocate(listOf(moved(dx = 40, dy = 100))))

        assertFalse("no tokenization to wait for", session.pending)
        assertEquals(1, tokenized)
        assertEquals(listOf("hello", "world"), view.shownBoxes.map { it.surface })
        assertEquals(
            "the boxes are on the moved line",
            400f - WordLookupSession.BOX_PAD_Y_DP * ctx.resources.displayMetrics.density,
            view.shownBoxes[0].rect.top,
        )
        assertTrue("a tap where the word is now picks it", session.onTapAt(190f, 415f))
        assertEquals(0, selected())
        assertEquals("the first load's settle is the only one reported", emptyList<Boolean>(), settled)
    }

    @Test fun `moving the lines closes a card, whose word has moved from under it`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)
        assertEquals(0, selected())

        assertTrue(session.relocate(listOf(moved(dx = 0, dy = 100))))

        assertNull(selected())
        assertNull(highlighted())
        assertEquals(listOf("hello", "world"), outlined())
        assertEquals("closed by the session, so the presentation goes on", 0, ended)
    }

    @Test fun `other lines are not moved but loaded`() {
        load(helloWorld)
        val other = line("goodbye world", 300, (0 until 13).map { 100 + it * 20 })
        assertFalse("another text is another read", session.relocate(listOf(other)))
        assertEquals(listOf("hello", "world"), view.shownBoxes.map { it.surface })

        session.load(listOf(other), null, 0L)
        settle()
        assertEquals(listOf("goodbye", "world"), view.shownBoxes.map { it.surface })
    }

    @Test fun `lines moved while their tokens are on the way keep the one tokenization, which lands where they are now`() {
        val gate = CompletableDeferred<Unit>()
        var tokenized = 0
        tokenizer = { text ->
            tokenized++
            gate.await()
            text.split(' ').filter { it.isNotEmpty() }.map { TokenSpan(it, it) }
        }
        session.load(listOf(helloWorld), null, 0L)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(session.pending)

        // A gesture moves them frame after frame while they are tokenized.
        assertTrue(session.relocate(listOf(moved(dx = 10, dy = 30))))
        assertTrue(session.relocate(listOf(moved(dx = 20, dy = 60))))
        assertTrue(session.relocate(listOf(moved(dx = 40, dy = 100))))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("still the first tokenization", session.pending)
        assertTrue("nothing drawn before the tokens are in", view.shownBoxes.isEmpty())

        gate.complete(Unit)
        settle()

        assertEquals("tokenized once", 1, tokenized)
        assertEquals(listOf("hello", "world"), view.shownBoxes.map { it.surface })
        assertEquals(
            "at the last place they were moved to",
            400f - WordLookupSession.BOX_PAD_Y_DP * ctx.resources.displayMetrics.density,
            view.shownBoxes[0].rect.top,
        )
        assertEquals(listOf(true), settled)
    }

    @Test fun `a word known by its text is found nearest to where it was picked, then under the point, then not at all`() {
        // "world" twice: 220..320 on the first line, 100..200 on the second.
        val second = line("world hello", 400, (0 until 11).map { 100 + it * 20 })
        load(helloWorld, second)
        val radius = 96f * ctx.resources.displayMetrics.density

        assertEquals("the one on the first line", 1, session.boxFor("world", 270f, 320f, radius))
        assertEquals("the one on the second line", 2, session.boxFor("world", 150f, 410f, radius))
        assertEquals(
            "a text this read does not have falls back to the word under the point",
            0, session.boxFor("absent", 150f, 315f, radius),
        )
        assertNull("no such text and no word there", session.boxFor("absent", 900f, 900f, radius))
        assertNull("the text exists, but too far from the point to be the same word", session.boxFor("hello", 900f, 900f, 10f))
    }

    @Test fun `a word sought by its text is measured against a slanted box as it is drawn, not the upright rectangle around it`() {
        // "w" on a line turned 20 degrees about (250, 120), 300 long and 40
        // tall in its own frame: its left end rises, its right end drops,
        // and the upright rectangle around it reaches down to y = 190.
        val slanted = OcrManager.OcrLine(
            text = "w", bounds = Rect(100, 50, 400, 190),
            angleDeg = 20f, orientedWidth = 300f, orientedHeight = 40f,
        )
        // The same word upright, under that rectangle's empty bottom-left corner.
        val upright = line("w", 200, listOf(100))
        load(slanted, upright)
        val radius = 96f * ctx.resources.displayMetrics.density

        // (140, 185) is inside the slanted word's rectangle but some 75 px
        // from the word itself, and 15 px above the upright one.
        assertEquals(1, session.boxFor("w", 140f, 185f, radius))
        assertEquals("on the slanted word's own raised end", 0, session.boxFor("w", 140f, 80f, radius))
    }

    @Test fun `opening a found word is a tap on it`() {
        load(helloWorld)
        session.open(1)
        assertEquals(1, selected())
        assertEquals(1, highlighted())
    }

    @Test fun `a host that keeps the boxes up when a card ends drops only the selection`() {
        load(helloWorld)
        session.onTapAt(150f, 315f)
        session.deselect()
        assertNull(selected())
        assertNull(highlighted())
        assertEquals("every word is outlined again", listOf("hello", "world"), outlined())
        assertTrue("the boxes stay", session.hasBoxes)
        assertTrue("and take the next tap", session.onTapAt(270f, 315f))
        assertEquals(1, selected())
    }

    @Test fun `a session hosted in an activity builds its card from the activity's own windows`() {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val inApp = WordLookupSession(
            kit = LookupLensKit.inActivity(activity),
            density = ctx.resources.displayMetrics.density,
            view = WordBoxesView(overlayThemedContext(ctx)),
            scope = scope,
            tokenize = { tokenizer(it) },
            onEnded = {},
            onBoxesSettled = {},
        )
        try {
            inApp.load(listOf(helloWorld), null, 0L)
            val deadline = System.currentTimeMillis() + 3000
            while (inApp.pending && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue(inApp.onTapAt(150f, 315f))
            assertTrue(inApp.hasCard)
            assertFalse(
                "no overlay window is involved",
                host.hasContentWindowOn(Display.DEFAULT_DISPLAY),
            )
        } finally {
            inApp.release()
        }
    }

    @Test fun `a host's shoulder hook reaches its card, and without one L1 and R1 on the card go unhandled`() {
        load(helloWorld)
        val window = requireNotNull(cardUp().rootViewForTest())
        assertFalse(
            "no hook, as the two-screen window builds it",
            window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_R1)),
        )
        assertFalse(window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_R1)))

        val steps = mutableListOf<Boolean>()
        val hooked = WordLookupSession(
            kit = LookupLensKit.overGame(
                context = ctx,
                displayCtx = ctx,
                wm = wm,
                overlayHost = host,
                displayId = Display.DEFAULT_DISPLAY,
            ),
            density = ctx.resources.displayMetrics.density,
            view = WordBoxesView(overlayThemedContext(ctx)),
            scope = scope,
            tokenize = { tokenizer(it) },
            onEnded = {},
            onBoxesSettled = {},
            onShoulderKey = { steps += it },
        )
        try {
            val card: MagnifierLens = hooked.field("magnifier")
            val screen = ctx.displaySizePx()
            assertTrue(card.show(150, 300, screen.x, screen.y, anchorHeight = 30))
            assertTrue(card.makeInteractive())
            val hookedWindow = requireNotNull(card.rootViewForTest())
            assertTrue(hookedWindow.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_L1)))
            assertTrue(hookedWindow.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_L1)))
            assertEquals("L1: the left", listOf(false), steps)
        } finally {
            hooked.release()
        }
    }

    // ── Jiten highlights ────────────────────────────────────────────────

    private val helloId = JitenWordIdentity(1, "hello", null, "hello")
    private val worldId = JitenWordIdentity(2, "world", null, "world")
    private val thirdId = JitenWordIdentity(3, "third", null, "third")
    private val otherId = JitenWordIdentity(4, "other", null, "other")
    private val wordsId = JitenWordIdentity(5, "words", null, "words")

    private val helloWorldIdentities = mapOf(
        (0 to 0) to helloId,
        (0 to 1) to worldId,
        (0 to 2) to thirdId,
    )

    private fun highlightSession(
        jitenChanges: Flow<Unit>? = null,
        jitenUpdateEligible: (suspend (JitenSession) -> JitenUpdateCheck)? = null,
        markerStyle: WordMarkerStyle = WordMarkerStyle.BOXES,
        highlightLoader: suspend (List<OcrManager.OcrLine>, List<List<TokenSpan>>) -> JitenHighlightResult,
    ): Pair<WordLookupSession, WordBoxesView> {
        val v = WordBoxesView(overlayThemedContext(ctx), markerStyle)
        val s = WordLookupSession(
            kit = LookupLensKit.overGame(
                context = ctx,
                displayCtx = ctx,
                wm = wm,
                overlayHost = host,
                displayId = Display.DEFAULT_DISPLAY,
            ),
            density = ctx.resources.displayMetrics.density,
            view = v,
            scope = scope,
            tokenize = { tokenizer(it) },
            onEnded = {},
            onBoxesSettled = { settled += it },
            jitenHighlights = highlightLoader,
            jitenChanges = jitenChanges,
            jitenUpdateEligible = jitenUpdateEligible,
        )
        return s to v
    }

    private fun colors(
        vararg pairs: Pair<Pair<Int, Int>, Int>,
        identities: Map<Pair<Int, Int>, JitenWordIdentity> = helloWorldIdentities,
    ): JitenHighlightResult =
        JitenHighlightResult(
            mapOf(*pairs),
            paletteActive = true,
            identitiesBySlot = identities,
            current = { true },
        )

    private fun render(target: WordBoxesView): Bitmap {
        target.measure(
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        target.layout(0, 0, 1200, 800)
        val bmp = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        target.draw(Canvas(bmp))
        return bmp
    }

    /** Whether any pixel on the marker of [box] (its top edge for boxes,
     *  its bottom edge or right edge for underlines) is painted. */
    private fun hasMarker(target: WordBoxesView, box: TapLookupGeometry.WordBox): Boolean {
        val bmp = render(target)
        val density = target.resources.displayMetrics.density
        val x = ((box.rect.left + box.rect.right) / 2f).toInt()
        val y = box.rect.top.toInt()
        for (dx in -2..2) for (dy in -3..3) {
            if (Color.alpha(bmp.getPixel((x + dx).coerceIn(0, 1199), (y + dy).coerceIn(0, 799))) > 0) return true
        }
        if (target.markerStyle == WordMarkerStyle.UNDERLINE) {
            val uy = kotlin.math.floor(box.rect.bottom - WordBoxesView.UNDERLINE_OFFSET_DP * density).toInt()
            for (dx in -2..2) for (dy in -2..2) {
                if (Color.alpha(bmp.getPixel((x + dx).coerceIn(0, 1199), (uy + dy).coerceIn(0, 799))) > 0) return true
            }
            if (box.vertical) {
                val ux = kotlin.math.floor(box.rect.right - WordBoxesView.UNDERLINE_OFFSET_DP * density).toInt()
                val vx = ((box.rect.top + box.rect.bottom) / 2f).toInt()
                for (dx in -2..2) for (dy in -2..2) {
                    if (Color.alpha(bmp.getPixel((ux + dx).coerceIn(0, 1199), (vx + dy).coerceIn(0, 799))) > 0) return true
                }
            }
        }
        return false
    }

    private fun settleSession(s: WordLookupSession) {
        val deadline = System.currentTimeMillis() + 3000
        while (s.pending && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitHighlight(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "never: $what" }
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `Jiten highlights apply after boxes land and survive relocate and status updates`() {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val (s, v) = highlightSession { _, _ ->
            started.complete(Unit)
            gate.await()
            colors((0 to 0) to Color.RED, (0 to 1) to Color.BLUE)
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            assertFalse("boxes do not wait for Jiten highlights", s.pending)
            assertEquals(listOf("hello", "world"), v.shownBoxes.map { it.surface })
            awaitHighlight("highlight loader starts") { started.isCompleted }
            assertTrue("no highlight before the loader answers", v.field<Map<Int, Int>>("highlights").isEmpty())

            gate.complete(Unit)
            awaitHighlight("highlights applied") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to Color.RED, 1 to Color.BLUE)
            }
            assertEquals(
                mapOf((0 to 0) to Color.RED, (0 to 1) to Color.BLUE),
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights"),
            )

            assertTrue(
                "relocate accepts the same lines moved",
                s.relocate(listOf(line("hello world", 340, (0 until 11).map { 100 + it * 20 }))),
            )
            assertEquals(
                "relocate reapplies the cached highlights",
                mapOf(0 to Color.RED, 1 to Color.BLUE),
                v.field<Map<Int, Int>>("highlights"),
            )

            s.updateJitenHighlight(worldId, listOf(JitenStatusKind.DUE))
            assertEquals(
                mapOf(0 to Color.RED, 1 to JITEN_COLOR_DUE),
                v.field<Map<Int, Int>>("highlights"),
            )
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.MASTERED))
            assertEquals(
                "a neutral state removes that word's highlight",
                mapOf(1 to JITEN_COLOR_DUE),
                v.field<Map<Int, Int>>("highlights"),
            )
            s.updateJitenHighlight(worldId, null)
            assertTrue(
                "null kinds removes the highlight",
                v.field<Map<Int, Int>>("highlights").isEmpty(),
            )
        } finally {
            s.release()
        }
        assertTrue("release clears the view's highlights", v.field<Map<Int, Int>>("highlights").isEmpty())
        assertTrue(
            "release clears the cached token colors",
            s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty(),
        )
    }

    @Test fun `a new load cancels and ignores a stale Jiten highlight result`() {
        val firstStarted = CompletableDeferred<Unit>()
        val firstGate = CompletableDeferred<Unit>()
        var calls = 0
        val (s, v) = highlightSession { _, _ ->
            if (++calls == 1) {
                firstStarted.complete(Unit)
                withContext(NonCancellable) { firstGate.await() }
                colors((0 to 0) to Color.RED)
            } else {
                colors((0 to 0) to Color.BLUE)
            }
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("first highlight loader starts") { firstStarted.isCompleted }

            val other = line("other", 300, (0 until 5).map { 500 + it * 20 })
            s.load(listOf(other), null, 0L)
            settleSession(s)
            awaitHighlight("the new load's highlights apply") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to Color.BLUE)
            }

            firstGate.complete(Unit)
            repeat(20) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(
                "an older load's result cannot overwrite the new load's colors",
                mapOf(0 to Color.BLUE),
                v.field<Map<Int, Int>>("highlights"),
            )
            assertEquals(
                mapOf((0 to 0) to Color.BLUE),
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights"),
            )
        } finally {
            s.release()
        }
    }

    @Test fun `a failed Jiten highlight loader leaves the boxes unhighlighted`() {
        var called = false
        val (s, v) = highlightSession { _, _ ->
            called = true
            error("highlights unavailable")
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("loader ran") { called }
            assertEquals(listOf("hello", "world"), v.shownBoxes.map { it.surface })
            assertFalse(s.pending)
            assertFalse(s.hasCard)
            assertTrue(v.field<Map<Int, Int>>("highlights").isEmpty())
            assertFalse("a failed loader falls back to accent markers", v.field<Boolean>("paletteActive"))
            assertTrue(s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty())
        } finally {
            s.release()
        }
    }

    @Test fun `colors whose eligibility check fails at publication are not applied`() {
        var called = false
        val (s, v) = highlightSession { _, _ ->
            called = true
            JitenHighlightResult(
                colors = mapOf((0 to 0) to Color.RED, (0 to 1) to Color.BLUE),
                current = { false },
            )
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("loader ran") { called }
            repeat(10) { idle(); Thread.sleep(5) }
            assertTrue("ineligible colors are not painted", v.field<Map<Int, Int>>("highlights").isEmpty())
            assertFalse("ineligible colors fall back to accent markers", v.field<Boolean>("paletteActive"))
            assertTrue(s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty())
        } finally {
            s.release()
        }
    }

    @Test fun `account or toggle invalidations clear shown colors, block old batches, and reload fresh ones`() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val gate = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val thirdStarted = CompletableDeferred<Unit>()
        var call = 0
        val (s, v) = highlightSession(
            highlightLoader = { _, _ ->
                when (++call) {
                    1 -> colors((0 to 0) to Color.RED, (0 to 1) to Color.BLUE)
                    2 -> {
                        secondStarted.complete(Unit)
                        withContext(NonCancellable) { gate.await() }
                        colors((0 to 0) to Color.BLUE)
                    }
                    else -> {
                        thirdStarted.complete(Unit)
                        withContext(NonCancellable) { gate.await() }
                        colors((0 to 0) to JITEN_COLOR_LEARNING)
                    }
                }
            },
            jitenChanges = changes,
        )
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("first highlights applied") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to Color.RED, 1 to Color.BLUE)
            }

            changes.tryEmit(Unit)
            awaitHighlight("invalidation falls back while the fresh batch starts") {
                secondStarted.isCompleted &&
                    v.field<Map<Int, Int>>("highlights").isEmpty() &&
                    !v.field<Boolean>("paletteActive") &&
                    s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty()
            }

            changes.tryEmit(Unit)
            awaitHighlight("the second invalidation reloads again") { thirdStarted.isCompleted }
            gate.complete(Unit)
            awaitHighlight("only the newest fresh batch paints") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_LEARNING)
            }
            assertTrue("the newest batch activates the palette", v.field<Boolean>("paletteActive"))
            assertEquals(
                mapOf((0 to 0) to JITEN_COLOR_LEARNING),
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights"),
            )
        } finally {
            s.release()
        }
        // After release the invalidation collector is gone.
        changes.tryEmit(Unit)
        repeat(5) { idle(); Thread.sleep(5) }
        assertTrue(v.field<Map<Int, Int>>("highlights").isEmpty())
    }

    @Test fun `status updates while the initial batch is pending survive it including explicit clears`() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val three = line("hello world third", 300, (0 until 17).map { 100 + it * 20 })
        val (s, v) = highlightSession { _, _ ->
            started.complete(Unit)
            gate.await()
            colors(
                (0 to 0) to JITEN_COLOR_NEW,
                (0 to 1) to JITEN_COLOR_NEW,
                (0 to 2) to JITEN_COLOR_NEW,
            )
        }
        try {
            s.load(listOf(three), null, 0L)
            settleSession(s)
            awaitHighlight("batch loader starts") { started.isCompleted }

            s.updateJitenHighlight(worldId, listOf(JitenStatusKind.DUE))
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.MASTERED))
            assertEquals(
                "no identity map yet: updates recolor nothing and wait for the batch",
                emptyMap<Int, Int>(),
                v.field<Map<Int, Int>>("highlights"),
            )

            gate.complete(Unit)
            awaitHighlight("batch merges around newer updates") {
                v.field<Map<Int, Int>>("highlights") ==
                    mapOf(1 to JITEN_COLOR_DUE, 2 to JITEN_COLOR_NEW)
            }
            assertEquals(
                "untouched word gets the batch color; updated and cleared words keep theirs",
                mapOf((0 to 1) to JITEN_COLOR_DUE, (0 to 2) to JITEN_COLOR_NEW),
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights"),
            )
        } finally {
            s.release()
        }
    }

    @Test fun `late highlight update stays clear after toggle off invalidation and clears when ineligible`() {
        var allowed = true
        val testSession = JitenSession(1L, "ak_test", "owner", 9, 0L)
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val (s, v) = highlightSession(
            jitenChanges = changes,
            jitenUpdateEligible = { _ ->
                if (allowed) JitenUpdateCheck.ALLOWED else JitenUpdateCheck.INELIGIBLE
            },
        ) { _, _ ->
            if (allowed) colors((0 to 0) to Color.RED, (0 to 1) to Color.BLUE)
            else JitenHighlightResult.EMPTY
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("initial highlights applied") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to Color.RED, 1 to Color.BLUE)
            }

            allowed = false
            changes.tryEmit(Unit)
            awaitHighlight("toggle off invalidation clears and falls back") {
                v.field<Map<Int, Int>>("highlights").isEmpty() &&
                    !v.field<Boolean>("paletteActive") &&
                    s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty()
            }

            val epochBefore = s.field<Long>("highlightEpoch")
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE), testSession)
            awaitHighlight("late update rejected while off") {
                s.field<Long>("highlightEpoch") > epochBefore
            }
            assertTrue("late update does not repaint", v.field<Map<Int, Int>>("highlights").isEmpty())
            assertTrue(s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty())

            allowed = true
            changes.tryEmit(Unit)
            awaitHighlight("toggle on reloads the active palette") {
                v.field<Boolean>("paletteActive") &&
                    v.field<Map<Int, Int>>("highlights") == mapOf(0 to Color.RED, 1 to Color.BLUE)
            }
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.LEARNING), testSession)
            awaitHighlight("an eligible update paints") {
                v.field<Map<Int, Int>>("highlights") ==
                    mapOf(0 to JITEN_COLOR_LEARNING, 1 to Color.BLUE)
            }
            allowed = false
            val epochBeforeClear = s.field<Long>("highlightEpoch")
            s.updateJitenHighlight(worldId, listOf(JitenStatusKind.DUE), testSession)
            awaitHighlight("an ineligible update clears shown colors and falls back") {
                s.field<Long>("highlightEpoch") > epochBeforeClear &&
                    v.field<Map<Int, Int>>("highlights").isEmpty() &&
                    !v.field<Boolean>("paletteActive")
            }
            assertTrue(s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty())
        } finally {
            s.release()
        }
    }

    @Test fun `highlight updates validate the producing session and accept account B without reload`() {
        val sessionA = JitenSession(1L, "ak_A", "owner_a", 9, 0L)
        val sessionB = JitenSession(2L, "ak_B", "owner_b", 9, 0L)
        var allowedSession = sessionA
        val reloadStarted = CompletableDeferred<Unit>()
        val reloadGate = CompletableDeferred<Unit>()
        var call = 0
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val (s, v) = highlightSession(
            jitenChanges = changes,
            jitenUpdateEligible = { session ->
                if (session == allowedSession) JitenUpdateCheck.ALLOWED else JitenUpdateCheck.STALE_SESSION
            },
        ) { _, _ ->
            if (++call == 1) colors((0 to 0) to JITEN_COLOR_NEW)
            else {
                reloadStarted.complete(Unit)
                withContext(NonCancellable) { reloadGate.await() }
                colors((0 to 0) to JITEN_COLOR_NEW)
            }
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("account A's initial color applied") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_NEW)
            }

            // Rotate A -> B: invalidation clears old identities/colors and
            // reloads; until the fresh batch lands the palette falls back.
            allowedSession = sessionB
            changes.tryEmit(Unit)
            awaitHighlight("rotation clears A's colors and falls back") {
                reloadStarted.isCompleted &&
                    v.field<Map<Int, Int>>("highlights").isEmpty() &&
                    !v.field<Boolean>("paletteActive")
            }

            // A late update from A must not validate against current B.
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE), sessionA)
            repeat(20) { idle(); Thread.sleep(5) }
            assertTrue("stale A update stays rejected", v.field<Map<Int, Int>>("highlights").isEmpty())
            assertTrue(s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty())

            // B's update is accepted while the fresh batch runs and applies
            // once that batch classifies the slot's identity, no new capture.
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.LEARNING), sessionB)
            reloadGate.complete(Unit)
            awaitHighlight("B's color paints with the fresh batch") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_LEARNING)
            }

            // With a validator wired, a session-less update is rejected too.
            s.updateJitenHighlight(worldId, listOf(JitenStatusKind.DUE))
            repeat(10) { idle(); Thread.sleep(5) }
            assertEquals(
                mapOf(0 to JITEN_COLOR_LEARNING),
                v.field<Map<Int, Int>>("highlights"),
            )
        } finally {
            s.release()
        }
    }

    @Test fun `an obsolete batch whose current check finishes late cannot overwrite the newer palette`() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val oldEntered = CompletableDeferred<Unit>()
        val oldGate = CompletableDeferred<Unit>()
        var call = 0
        val (s, v) = highlightSession(jitenChanges = changes) { _, _ ->
            if (++call == 1) {
                JitenHighlightResult(
                    colors = mapOf(
                        (0 to 0) to JITEN_COLOR_NEW,
                        (0 to 1) to JITEN_COLOR_NEW,
                    ),
                    paletteActive = true,
                    identitiesBySlot = helloWorldIdentities,
                    current = {
                        oldEntered.complete(Unit)
                        withContext(NonCancellable) { oldGate.await() }
                        false
                    },
                )
            } else {
                colors((0 to 0) to JITEN_COLOR_DUE, (0 to 1) to JITEN_COLOR_LEARNING)
            }
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("old batch reached its current check") { oldEntered.isCompleted }

            changes.tryEmit(Unit)
            awaitHighlight("fresh batch painted its palette") {
                v.field<Boolean>("paletteActive") &&
                    v.field<Map<Int, Int>>("highlights") ==
                    mapOf(0 to JITEN_COLOR_DUE, 1 to JITEN_COLOR_LEARNING)
            }

            oldGate.complete(Unit)
            repeat(20) { idle(); Thread.sleep(5) }
            assertTrue(
                "the old batch's late false check must not clear the newer palette",
                v.field<Boolean>("paletteActive"),
            )
            assertEquals(
                mapOf(0 to JITEN_COLOR_DUE, 1 to JITEN_COLOR_LEARNING),
                v.field<Map<Int, Int>>("highlights"),
            )
        } finally {
            s.release()
        }
    }

    @Test fun `invalidation drops old identities and merges deferred updates only against new batch identities`() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val reloadStarted = CompletableDeferred<Unit>()
        val reloadGate = CompletableDeferred<Unit>()
        val newHelloId = JitenWordIdentity(9, "hello", null, "hello")
        var call = 0
        val (s, v) = highlightSession(jitenChanges = changes) { _, _ ->
            if (++call == 1) {
                colors((0 to 0) to JITEN_COLOR_NEW, (0 to 1) to JITEN_COLOR_LEARNING)
            } else {
                reloadStarted.complete(Unit)
                withContext(NonCancellable) { reloadGate.await() }
                JitenHighlightResult(
                    colors = mapOf((0 to 0) to JITEN_COLOR_DUE),
                    paletteActive = true,
                    identitiesBySlot = mapOf((0 to 0) to newHelloId, (0 to 1) to worldId),
                    current = { true },
                )
            }
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("initial identities and colors applied") {
                v.field<Map<Int, Int>>("highlights") ==
                    mapOf(0 to JITEN_COLOR_NEW, 1 to JITEN_COLOR_LEARNING)
            }

            changes.tryEmit(Unit)
            awaitHighlight("invalidation clears old identities and falls back") {
                reloadStarted.isCompleted &&
                    !v.field<Boolean>("paletteActive") &&
                    v.field<Map<Int, Int>>("highlights").isEmpty() &&
                    s.field<Map<Pair<Int, Int>, JitenWordIdentity>>("tokenIdentities").isEmpty()
            }

            // The old slot identity's review and the new identity's review
            // both arrive before the new batch classifies the slots.
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE))
            s.updateJitenHighlight(newHelloId, listOf(JitenStatusKind.LEARNING))
            repeat(5) { idle(); Thread.sleep(5) }
            assertTrue("updates wait for the new identity map", v.field<Map<Int, Int>>("highlights").isEmpty())

            reloadGate.complete(Unit)
            awaitHighlight("new batch ignores old identity and applies the new pending update") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_LEARNING)
            }
            assertEquals(
                mapOf((0 to 0) to newHelloId, (0 to 1) to worldId),
                s.field<Map<Pair<Int, Int>, JitenWordIdentity>>("tokenIdentities"),
            )

            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE))
            repeat(10) { idle(); Thread.sleep(5) }
            assertEquals(
                "the old slot identity cannot repaint the new slot owner",
                mapOf(0 to JITEN_COLOR_LEARNING),
                v.field<Map<Int, Int>>("highlights"),
            )

            s.updateJitenHighlight(newHelloId, listOf(JitenStatusKind.DUE))
            awaitHighlight("the new slot identity recolors its box") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_DUE)
            }
        } finally {
            s.release()
        }
    }

    @Test fun `a stale session update neither clears B's colors nor cancels B's batch in flight`() {
        val sessionA = JitenSession(1L, "ak_A", "owner_a", 9, 0L)
        val sessionB = JitenSession(2L, "ak_B", "owner_b", 9, 0L)
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val (s, v) = highlightSession(
            jitenUpdateEligible = { session ->
                if (session == sessionB) JitenUpdateCheck.ALLOWED else JitenUpdateCheck.STALE_SESSION
            },
        ) { _, _ ->
            started.complete(Unit)
            gate.await()
            colors((0 to 0) to JITEN_COLOR_NEW)
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("B's batch loader starts") { started.isCompleted }

            // Stale A arrives while B's batch is in flight: B's batch must
            // neither be cancelled nor its epoch invalidated.
            val epochBefore = s.field<Long>("highlightEpoch")
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE), sessionA)
            repeat(10) { idle(); Thread.sleep(5) }
            assertEquals("stale A does not clear/invalidate", epochBefore, s.field<Long>("highlightEpoch"))

            gate.complete(Unit)
            awaitHighlight("B's batch completes and applies") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_NEW)
            }

            // Stale A after B's colors are painted is also a no-op; so is a
            // session-less callback.
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE), sessionA)
            s.updateJitenHighlight(worldId, listOf(JitenStatusKind.LEARNING))
            repeat(20) { idle(); Thread.sleep(5) }
            assertEquals(
                "B's painted colors stay",
                mapOf(0 to JITEN_COLOR_NEW),
                v.field<Map<Int, Int>>("highlights"),
            )
            assertEquals(
                mapOf((0 to 0) to JITEN_COLOR_NEW),
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights"),
            )
            assertEquals("no stale clear invalidated the epoch", epochBefore, s.field<Long>("highlightEpoch"))
        } finally {
            s.release()
        }
    }

    @Test fun `an unreadable eligibility check preserves B's painted colors and batch`() {
        val sessionB = JitenSession(2L, "ak_B", "owner_b", 9, 0L)
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var readFails = false
        val (s, v) = highlightSession(
            jitenUpdateEligible = { session ->
                when {
                    session != sessionB -> JitenUpdateCheck.STALE_SESSION
                    readFails -> JitenUpdateCheck.UNKNOWN
                    else -> JitenUpdateCheck.ALLOWED
                }
            },
        ) { _, _ ->
            started.complete(Unit)
            gate.await()
            colors((0 to 0) to JITEN_COLOR_NEW)
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("B's batch loader starts") { started.isCompleted }

            // Preference read fails while B's batch is in flight: unknown
            // eligibility must be a no-op, not clear or cancel B's batch.
            val epochBefore = s.field<Long>("highlightEpoch")
            readFails = true
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE), sessionB)
            repeat(10) { idle(); Thread.sleep(5) }
            assertEquals("unknown check leaves the epoch alone", epochBefore, s.field<Long>("highlightEpoch"))

            gate.complete(Unit)
            awaitHighlight("B's batch completes and applies") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_NEW)
            }

            // A failed eligibility read after B painted is also a no-op.
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE), sessionB)
            repeat(20) { idle(); Thread.sleep(5) }
            assertEquals(
                mapOf(0 to JITEN_COLOR_NEW),
                v.field<Map<Int, Int>>("highlights"),
            )
            assertEquals(
                mapOf((0 to 0) to JITEN_COLOR_NEW),
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights"),
            )
            assertEquals("unknown check never invalidated", epochBefore, s.field<Long>("highlightEpoch"))
        } finally {
            s.release()
        }
    }

    @Test fun `old word update while replacement tokenization is pending does not stick to a new word slot`() {
        val tokStarted = CompletableDeferred<Unit>()
        val tokGate = CompletableDeferred<Unit>()
        tokenizer = { text ->
            if (text == "other words") {
                tokStarted.complete(Unit)
                withContext(NonCancellable) { tokGate.await() }
            }
            text.split(' ').filter { it.isNotEmpty() }.map { TokenSpan(it, it) }
        }
        var loads = 0
        val (s, v) = highlightSession { _, _ ->
            if (++loads == 1) {
                colors((0 to 0) to Color.RED, (0 to 1) to Color.BLUE)
            } else {
                colors(
                    (0 to 0) to JITEN_COLOR_NEW,
                    (0 to 1) to JITEN_COLOR_NEW,
                    identities = mapOf((0 to 0) to otherId, (0 to 1) to wordsId),
                )
            }
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("first highlights applied") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to Color.RED, 1 to Color.BLUE)
            }

            val other = line("other words", 300, (0 until 11).map { 100 + it * 20 })
            s.load(listOf(other), null, 0L)
            awaitHighlight("replacement tokenization starts") { tokStarted.isCompleted }
            assertTrue("boxes are still the old ones", s.pending)

            // A stale callback for the old word must be rejected while the
            // replacement tokenization is pending: its slot will belong to
            // another word.
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE))
            repeat(5) { idle(); Thread.sleep(5) }
            assertTrue(
                "no old-word highlight state recorded during pending",
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights").isEmpty(),
            )

            tokGate.complete(Unit)
            settleSession(s)
            awaitHighlight("new word's batch colors apply") {
                v.field<Map<Int, Int>>("highlights") ==
                    mapOf(0 to JITEN_COLOR_NEW, 1 to JITEN_COLOR_NEW)
            }
            assertEquals(2, loads)

            // A late callback for a word no longer boxed cannot match a new
            // box at the same slot either.
            s.updateJitenHighlight(helloId, listOf(JitenStatusKind.DUE))
            repeat(10) { idle(); Thread.sleep(5) }
            assertEquals(
                mapOf(0 to JITEN_COLOR_NEW, 1 to JITEN_COLOR_NEW),
                v.field<Map<Int, Int>>("highlights"),
            )
        } finally {
            s.release()
        }
    }

    @Test fun `invalidation while tokenization is pending still accepts the fresh batch after it`() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val tokStarted = CompletableDeferred<Unit>()
        val tokGate = CompletableDeferred<Unit>()
        tokenizer = { text ->
            if (text == "other words") {
                tokStarted.complete(Unit)
                withContext(NonCancellable) { tokGate.await() }
            }
            text.split(' ').filter { it.isNotEmpty() }.map { TokenSpan(it, it) }
        }
        val loaderStarted = CompletableDeferred<Unit>()
        val (s, v) = highlightSession(jitenChanges = changes) { _, _ ->
            loaderStarted.complete(Unit)
            colors((0 to 0) to JITEN_COLOR_NEW)
        }
        try {
            val other = line("other words", 300, (0 until 11).map { 100 + it * 20 })
            s.load(listOf(other), null, 0L)
            awaitHighlight("tokenization starts") { tokStarted.isCompleted }
            assertTrue(s.pending)

            val epoch0 = s.field<Long>("highlightEpoch")
            changes.tryEmit(Unit)
            awaitHighlight("first invalidation observed while pending") {
                s.field<Long>("highlightEpoch") > epoch0
            }
            val epoch1 = s.field<Long>("highlightEpoch")
            changes.tryEmit(Unit)
            awaitHighlight("second invalidation observed while pending") {
                s.field<Long>("highlightEpoch") > epoch1
            }
            assertTrue("still tokenizing after the toggles", s.pending)

            tokGate.complete(Unit)
            settleSession(s)
            awaitHighlight("batch loader starts after tokenization") { loaderStarted.isCompleted }
            awaitHighlight("fresh batch colors apply") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_NEW)
            }
        } finally {
            s.release()
        }
    }

    @Test fun `a Jiten state callback from the lens controller recolors captured boxes`() {
        val (s, v) = highlightSession { _, _ ->
            colors((0 to 0) to JITEN_COLOR_NEW)
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("initial Jiten highlight applied") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_NEW)
            }
            val lookup = s.field<DragLookupController>("lookup")
            val callback = requireNotNull(lookup.onJitenIdentityStateChanged)
            val session = JitenSession(1L, "ak_test", "owner", 9, 0L)

            callback(helloId, listOf(JitenStatusKind.LEARNING), session)
            awaitHighlight("the review state recolors the box") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_LEARNING)
            }
            callback(worldId, listOf(JitenStatusKind.DUE), session)
            awaitHighlight("another word recolors independently") {
                v.field<Map<Int, Int>>("highlights") ==
                    mapOf(0 to JITEN_COLOR_LEARNING, 1 to JITEN_COLOR_DUE)
            }
        } finally {
            s.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `fallback draws accent markers for all boxes in both styles while active neutral draws none`() {
        for (style in listOf(WordMarkerStyle.BOXES, WordMarkerStyle.UNDERLINE)) {
            var activeNeutral = false
            val started = CompletableDeferred<Unit>()
            val (s, v) = highlightSession(markerStyle = style) { _, _ ->
                started.complete(Unit)
                if (activeNeutral) {
                    JitenHighlightResult(
                        colors = emptyMap(),
                        paletteActive = true,
                        identitiesBySlot = helloWorldIdentities,
                        current = { true },
                    )
                } else {
                    JitenHighlightResult.EMPTY
                }
            }
            try {
                s.load(listOf(helloWorld), null, 0L)
                settleSession(s)
                awaitHighlight("$style fallback loader ran") { started.isCompleted }
                awaitHighlight("$style falls back") { !v.field<Boolean>("paletteActive") }
                for (box in v.shownBoxes) {
                    assertTrue("$style fallback marker on ${box.surface}", hasMarker(v, box))
                }

                activeNeutral = true
                s.load(listOf(helloWorld), null, 0L)
                settleSession(s)
                awaitHighlight("$style active neutral applied") { v.field<Boolean>("paletteActive") }
                for (box in v.shownBoxes) {
                    assertFalse("$style active neutral box unmarked on ${box.surface}", hasMarker(v, box))
                }
            } finally {
                s.release()
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `toggle changes recompute highlights off to fallback accent and on back to colors`() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        var enabled = true
        var calls = 0
        val (s, v) = highlightSession(jitenChanges = changes) { _, _ ->
            calls++
            if (enabled) colors((0 to 0) to Color.RED, (0 to 1) to Color.BLUE)
            else JitenHighlightResult.EMPTY
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("initial colors applied") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to Color.RED, 1 to Color.BLUE) &&
                    v.field<Boolean>("paletteActive")
            }
            assertEquals(1, calls)

            enabled = false
            changes.tryEmit(Unit)
            awaitHighlight("toggle off recomputes to fallback accent") {
                calls >= 2 &&
                    !v.field<Boolean>("paletteActive") &&
                    v.field<Map<Int, Int>>("highlights").isEmpty()
            }
            assertTrue(
                "fallback markers stay visible",
                v.shownBoxes.all { hasMarker(v, it) },
            )

            enabled = true
            changes.tryEmit(Unit)
            awaitHighlight("toggle on recomputes palette colors") {
                calls >= 3 &&
                    v.field<Boolean>("paletteActive") &&
                    v.field<Map<Int, Int>>("highlights") == mapOf(0 to Color.RED, 1 to Color.BLUE)
            }
            assertTrue(
                "palette-colored markers draw",
                v.shownBoxes.all { hasMarker(v, it) },
            )
        } finally {
            s.release()
        }
    }

    @Test fun `same-surface alternative review recolors only its identity and neutral removes only its box`() {
        val idA = JitenWordIdentity(10, "明日", "あした", "明日")
        val idB = JitenWordIdentity(10, "明日", "あす", "明日")
        val twice = line("明日 明日", 300, listOf(100, 120, 0, 400, 420))
        val (s, v) = highlightSession { _, _ ->
            JitenHighlightResult(
                colors = mapOf(
                    (0 to 0) to JITEN_COLOR_NEW,
                    (0 to 1) to JITEN_COLOR_LEARNING,
                ),
                paletteActive = true,
                identitiesBySlot = mapOf((0 to 0) to idA, (0 to 1) to idB),
                current = { true },
            )
        }
        try {
            s.load(listOf(twice), null, 0L)
            settleSession(s)
            awaitHighlight("initial same-surface colors applied") {
                v.field<Map<Int, Int>>("highlights") ==
                    mapOf(0 to JITEN_COLOR_NEW, 1 to JITEN_COLOR_LEARNING)
            }
            val lookup = s.field<DragLookupController>("lookup")
            val callback = requireNotNull(lookup.onJitenIdentityStateChanged)
            val session = JitenSession(1L, "ak_test", "owner", 9, 0L)

            callback(idB, listOf(JitenStatusKind.DUE), session)
            awaitHighlight("the alternative's review recolors only its slot") {
                v.field<Map<Int, Int>>("highlights") ==
                    mapOf(0 to JITEN_COLOR_NEW, 1 to JITEN_COLOR_DUE)
            }
            assertEquals(
                mapOf((0 to 0) to JITEN_COLOR_NEW, (0 to 1) to JITEN_COLOR_DUE),
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights"),
            )

            callback(idA, listOf(JitenStatusKind.MASTERED), session)
            awaitHighlight("neutral removes only that identity's box") {
                v.field<Map<Int, Int>>("highlights") == mapOf(1 to JITEN_COLOR_DUE)
            }
            assertEquals(
                mapOf((0 to 1) to JITEN_COLOR_DUE),
                s.field<Map<Pair<Int, Int>, Int>>("tokenHighlights"),
            )
        } finally {
            s.release()
        }
    }

    @Test fun `a multi-reading box's displayed identity matches its lens row and review recolors that box`() {
        val entry = DictionaryEntry(
            slug = "明日",
            packId = 3L,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(
                Headword("明日", "あした"),
                Headword("明日", "あす"),
            ),
            senses = emptyList(),
        )
        val display = entry.headwordDisplay(entry.selectHeadword("あす", "明日", null), "あす")
        val lensRowIdentity = requireNotNull(
            jitenDisplayedWordIdentity(entry, display, "明日", display.reading, "あす"),
        )
        assertEquals(
            JitenWordIdentity(3, "明日", "あす", "あす"),
            lensRowIdentity,
        )
        val (s, v) = highlightSession { _, _ ->
            JitenHighlightResult(
                colors = mapOf((0 to 0) to JITEN_COLOR_NEW),
                paletteActive = true,
                identitiesBySlot = mapOf((0 to 0) to lensRowIdentity),
                current = { true },
            )
        }
        try {
            s.load(listOf(line("あす", 300, listOf(100, 120))), null, 0L)
            settleSession(s)
            awaitHighlight("multi-reading box initial color applied") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_NEW)
            }
            val lookup = s.field<DragLookupController>("lookup")
            val callback = requireNotNull(lookup.onJitenIdentityStateChanged)
            callback(lensRowIdentity, listOf(JitenStatusKind.DUE), JitenSession(1L, "ak_test", "owner", 9, 0L))
            awaitHighlight("the lens row's identity recolors that box") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_DUE)
            }
        } finally {
            s.release()
        }
    }

    @Test fun `identity updates do not recolor when the slot identity map has not loaded`() {
        val (s, v) = highlightSession { _, _ ->
            JitenHighlightResult(
                colors = mapOf((0 to 0) to JITEN_COLOR_NEW),
                paletteActive = true,
                current = { true },
            )
        }
        try {
            s.load(listOf(helloWorld), null, 0L)
            settleSession(s)
            awaitHighlight("initial color applied without identities") {
                v.field<Map<Int, Int>>("highlights") == mapOf(0 to JITEN_COLOR_NEW)
            }
            val lookup = s.field<DragLookupController>("lookup")
            val callback = requireNotNull(lookup.onJitenIdentityStateChanged)
            val session = JitenSession(1L, "ak_test", "owner", 9, 0L)

            callback(helloId, listOf(JitenStatusKind.DUE), session)
            repeat(10) { idle(); Thread.sleep(5) }
            assertEquals(
                "no identity map means no recolor (never matched by surface)",
                mapOf(0 to JITEN_COLOR_NEW),
                v.field<Map<Int, Int>>("highlights"),
            )
        } finally {
            s.release()
        }
    }

    private companion object {
        /** A laid-out row's height in the page's CSS px
         *  ([MagnifierLens.layoutRowsForTest]). */
        const val ROW_CSS_PX = 300
    }
}
