package com.playtranslate.ui

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.Looper
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.language.AnnotatedSpan
import com.playtranslate.language.AnnotationDepth
import com.playtranslate.language.PreloadResult
import com.playtranslate.language.ReadingPart
import com.playtranslate.language.SentenceAnnotation
import com.playtranslate.language.SourceLangId
import com.playtranslate.language.SourceLanguageEngine
import com.playtranslate.language.SourceLanguageEngines
import com.playtranslate.language.SourceLanguageProfiles
import com.playtranslate.language.TokenSpan
import com.playtranslate.model.DictionaryResponse
import com.playtranslate.model.TextSegments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.ConcurrentHashMap

/**
 * The source text's JitenReader status colors on [TranslationSectionBinder]:
 * painted as foreground spans, preserved through the word-lookup background
 * highlight and every furigana/text swap (including with no active word
 * highlight), clamped safely, and cleared when the colors clear or a new
 * source binds (while a same-text bind keeps them).
 */
@RunWith(RobolectricTestRunner::class)
class TranslationSectionBinderJitenColorTest {

    private class Host : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_PlayTranslate)
            super.onCreate(savedInstanceState)
        }
    }

    private class FuriganaEngine : SourceLanguageEngine {
        override val profile = SourceLanguageProfiles[SourceLangId.JA]
        override suspend fun preload(): PreloadResult = PreloadResult.Success
        override suspend fun tokenize(text: String): List<TokenSpan> = emptyList()
        override suspend fun lookup(word: String, reading: String?): DictionaryResponse? = null
        override suspend fun annotate(text: String, depth: AnnotationDepth): SentenceAnnotation =
            SentenceAnnotation(
                text, SourceLangId.JA, 0,
                listOf(
                    AnnotatedSpan(
                        0, 1, "猫", reading = "ねこ",
                        furigana = listOf(ReadingPart("猫", "ねこ")),
                    ),
                    AnnotatedSpan(
                        2, 5, "食べる", reading = "たべる",
                        furigana = listOf(ReadingPart("食べる", "たべる")),
                    ),
                ),
            )
        override fun close() {}
    }

    private val app: Context = ApplicationProvider.getApplicationContext()
    private lateinit var controller: ActivityController<Host>
    private lateinit var activity: Host
    private lateinit var prefs: Prefs
    private lateinit var root: View
    private lateinit var binder: TranslationSectionBinder
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Suppress("UNCHECKED_CAST")
    private val engines: ConcurrentHashMap<SourceLangId, SourceLanguageEngine>
        get() = ReflectionHelpers.getStaticField(SourceLanguageEngines::class.java, "cache")

    @Before
    fun setUp() {
        app.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        SourceLanguageEngines.release(SourceLangId.JA)
        engines[SourceLangId.JA] = FuriganaEngine()
        controller = Robolectric.buildActivity(Host::class.java).setup()
        activity = controller.get()
        prefs = Prefs(activity)
        root = LayoutInflater.from(activity).inflate(R.layout.fragment_translation_result, null)
        binder = TranslationSectionBinder(
            root, activity, prefs, scope, TtsAlertTarget.InActivity(activity),
            PopoverHost(root as FrameLayout),
        )
    }

    @After
    fun tearDown() {
        binder.release()
        scope.cancel()
        SourceLanguageEngines.release(SourceLangId.JA)
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        app.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun assertColors(text: Spanned, expected: Map<IntRange, Int>) {
        val spans = text.getSpans(0, text.length, JitenSourceColorSpan::class.java)
        assertEquals("number of Jiten color spans", expected.size, spans.size)
        val actual = spans.associate { span ->
            (text.getSpanStart(span)..(text.getSpanEnd(span) - 1)) to span.foregroundColor
        }
        assertEquals(expected, actual)
    }

    @Test
    fun `Jiten colors paint source text, preserve furigana and word highlight, and clear`() {
        prefs.showFuriganaInline = true
        binder.bindSource(TextSegments.ofText(TEXT))
        idle()
        var text = binder.tvOriginal.text as Spanned
        assertEquals(TEXT, text.toString())
        assertEquals(
            "precondition: furigana spans landed",
            2, text.getSpans(0, text.length, FuriganaSpan::class.java).size,
        )

        val colors = mapOf(0..0 to JITEN_COLOR_NEW, 2..4 to JITEN_COLOR_LEARNING)
        binder.setJitenHighlights(colors)
        text = binder.tvOriginal.text as Spanned
        assertColors(text, colors)
        assertEquals(2, text.getSpans(0, text.length, FuriganaSpan::class.java).size)

        // The accent word highlight preserves both Jiten colors and ruby.
        binder.setWordHighlight(2..4)
        text = binder.tvOriginal.text as Spanned
        assertColors(text, colors)
        val bg = text.getSpans(0, text.length, BackgroundColorSpan::class.java)
        assertEquals(1, bg.size)
        assertEquals(2, text.getSpanStart(bg.single()))
        assertEquals(5, text.getSpanEnd(bg.single()))
        assertEquals(2, text.getSpans(0, text.length, FuriganaSpan::class.java).size)

        // Re-applying furigana keeps colors, highlight and ruby.
        binder.applyFurigana()
        idle()
        text = binder.tvOriginal.text as Spanned
        assertColors(text, colors)
        assertEquals(1, text.getSpans(0, text.length, BackgroundColorSpan::class.java).size)
        assertEquals(2, text.getSpans(0, text.length, FuriganaSpan::class.java).size)

        // Turning furigana off swaps to plain text but keeps colors + highlight.
        prefs.showFuriganaInline = false
        binder.applyFurigana()
        idle()
        text = binder.tvOriginal.text as Spanned
        assertColors(text, colors)
        assertEquals(0, text.getSpans(0, text.length, FuriganaSpan::class.java).size)
        assertEquals(1, text.getSpans(0, text.length, BackgroundColorSpan::class.java).size)

        // With no active word highlight, applyFurigana still reapplies colors.
        binder.setWordHighlight(null)
        prefs.showFuriganaInline = true
        binder.applyFurigana()
        idle()
        text = binder.tvOriginal.text as Spanned
        assertColors(text, colors)
        assertEquals(0, text.getSpans(0, text.length, BackgroundColorSpan::class.java).size)
        assertEquals(2, text.getSpans(0, text.length, FuriganaSpan::class.java).size)

        // Out-of-range colors are discarded safely.
        binder.setJitenHighlights(mapOf(0..0 to JITEN_COLOR_DUE, 50..60 to JITEN_COLOR_NEW))
        text = binder.tvOriginal.text as Spanned
        assertColors(text, mapOf(0..0 to JITEN_COLOR_DUE))

        binder.setJitenHighlights(emptyMap())
        text = binder.tvOriginal.text as Spanned
        assertTrue(text.getSpans(0, text.length, JitenSourceColorSpan::class.java).isEmpty())
        assertEquals(
            "clearing colors leaves furigana intact",
            2, text.getSpans(0, text.length, FuriganaSpan::class.java).size,
        )
    }

    @Test
    fun `furigana span draws base and ruby in the Jiten color when covered`() {
        prefs.showFuriganaInline = true
        binder.bindSource(TextSegments.ofText(TEXT))
        idle()
        binder.setJitenHighlights(mapOf(0..0 to JITEN_COLOR_NEW, 2..4 to JITEN_COLOR_DUE))
        val spanned = binder.tvOriginal.text as Spanned
        val cat = spanned.getSpans(0, spanned.length, FuriganaSpan::class.java)
            .single { spanned.getSpanStart(it) == 0 && spanned.getSpanEnd(it) == 1 }

        val recorder = TextCanvas()
        val paint = Paint().apply {
            color = 0xFF000000.toInt()
            textSize = 40f
        }
        cat.draw(recorder, spanned, 0, 1, 0f, 0, 40, 60, paint)

        val base = recorder.texts.singleOrNull { it.text == "猫" }
        assertTrue("base draw recorded (${recorder.texts})", base != null)
        assertEquals("base glyph uses the Jiten color", JITEN_COLOR_NEW, base!!.color)
        assertEquals("base size is preserved", 40f, base.size, 0.01f)
        val ruby = recorder.texts.singleOrNull { it.text == "ねこ" }
        assertTrue("ruby draw recorded (${recorder.texts})", ruby != null)
        assertEquals("ruby follows the base's Jiten color", JITEN_COLOR_NEW, ruby!!.color)
        assertEquals("ruby stays half size", 20f, ruby.size, 0.01f)
    }

    @Test
    fun `binder paints only supplied state colors and clears all`() {
        prefs.showFuriganaInline = false
        binder.bindSource(TextSegments.ofText(TEXT))
        val colors = mapOf(
            0..0 to JITEN_COLOR_NEW,
            2..4 to JITEN_COLOR_LEARNING,
        )
        binder.setJitenHighlights(colors)
        assertColors(binder.tvOriginal.text as Spanned, colors)

        binder.setJitenHighlights(emptyMap())
        val text = binder.tvOriginal.text as Spanned
        assertTrue(
            "clearing removes every state color",
            text.getSpans(0, text.length, JitenSourceColorSpan::class.java).isEmpty(),
        )
    }

    @Test
    fun `updating a range with a null color removes only that range's color`() {
        prefs.showFuriganaInline = false
        binder.bindSource(TextSegments.ofText(TEXT))
        binder.setJitenHighlights(
            mapOf(0..0 to JITEN_COLOR_NEW, 2..4 to JITEN_COLOR_DUE),
        )

        binder.updateJitenHighlights(listOf(2..4), null)
        assertColors(
            binder.tvOriginal.text as Spanned,
            mapOf(0..0 to JITEN_COLOR_NEW),
        )

        binder.updateJitenHighlights(listOf(2..4), JITEN_COLOR_LEARNING)
        assertColors(
            binder.tvOriginal.text as Spanned,
            mapOf(0..0 to JITEN_COLOR_NEW, 2..4 to JITEN_COLOR_LEARNING),
        )
    }

    @Test
    fun `binding new source clears Jiten colors while a same-text bind keeps them`() {
        prefs.showFuriganaInline = false
        binder.bindSource(TextSegments.ofText(TEXT))
        binder.setJitenHighlights(mapOf(0..0 to JITEN_COLOR_NEW))
        assertColors(
            binder.tvOriginal.text as Spanned,
            mapOf(0..0 to JITEN_COLOR_NEW),
        )

        binder.bindSource(TextSegments.ofText(TEXT))
        assertEquals(TEXT, binder.tvOriginal.text.toString())
        assertColors(
            "same-text bind is a no-op",
            binder.tvOriginal.text as Spanned,
            mapOf(0..0 to JITEN_COLOR_NEW),
        )

        binder.bindSource(TextSegments.ofText("犬が走る。"))
        val text = binder.tvOriginal.text as Spanned
        assertEquals("犬が走る。", text.toString())
        assertTrue(text.getSpans(0, text.length, JitenSourceColorSpan::class.java).isEmpty())
    }

    private fun assertColors(message: String, text: Spanned, expected: Map<IntRange, Int>) {
        val spans = text.getSpans(0, text.length, JitenSourceColorSpan::class.java)
        assertEquals("$message: number of Jiten color spans", expected.size, spans.size)
        val actual = spans.associate { span ->
            (text.getSpanStart(span)..(text.getSpanEnd(span) - 1)) to span.foregroundColor
        }
        assertEquals(message, expected, actual)
    }

    private data class DrawnText(val text: String, val color: Int, val size: Float)

    private class TextCanvas : Canvas() {
        val texts = mutableListOf<DrawnText>()

        override fun drawText(
            text: CharSequence, start: Int, end: Int, x: Float, y: Float, paint: Paint,
        ) {
            texts += DrawnText(
                text.subSequence(start, end).toString(),
                paint.color,
                paint.textSize,
            )
        }

        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            texts += DrawnText(text, paint.color, paint.textSize)
        }
    }

    private companion object {
        const val TEXT = "猫が食べる。"
    }
}
