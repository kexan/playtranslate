package com.playtranslate.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.R
import com.playtranslate.WordMarkerStyle
import com.playtranslate.overlayThemedContext
import com.playtranslate.themeColor
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * What [WordBoxesView] draws of its words: rounded box outlines by default
 * ([WordMarkerStyle.BOXES]) or rounded underlines when selected
 * ([WordMarkerStyle.UNDERLINE]), only for boxes with a highlight color, and
 * every one or only those it was told to keep ([WordBoxesView.setOutlined]),
 * as while a word's card is up. Two words on one line, drawn into a bitmap
 * and read on each box's edges (or on its underline), never in its middle.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WordBoxesViewTest {

    private val ctx: Context = overlayThemedContext(ApplicationProvider.getApplicationContext())
    private val view = WordBoxesView(ctx)
    private val underlined = WordBoxesView(ctx, WordMarkerStyle.UNDERLINE)
    private val density = ctx.resources.displayMetrics.density
    private val accent = ctx.themeColor(R.attr.ptAccent)

    private val styles = WordMarkerStyle.entries
    private fun viewFor(style: WordMarkerStyle) = if (style == WordMarkerStyle.BOXES) view else underlined

    private fun word(left: Float, surface: String) =
        TapLookupGeometry.WordBox(0, 0, 0, surface, RectF(left, 100f, left + 100f, 160f))

    private fun render(target: WordBoxesView): Bitmap {
        target.measure(
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        target.layout(0, 0, 800, 600)
        val bmp = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        target.draw(Canvas(bmp))
        return bmp
    }

    private fun pixel(target: WordBoxesView, x: Int, y: Int): Int = render(target).getPixel(x, y)

    private fun horizontalUnderlineY(bottom: Float): Int =
        floor(bottom - WordBoxesView.UNDERLINE_OFFSET_DP * density).toInt()

    private fun verticalUnderlineX(right: Float): Int =
        floor(right - WordBoxesView.UNDERLINE_OFFSET_DP * density).toInt()

    /** The drawn pixel marking the box starting at [left]: its top edge for
     *  boxes or its bottom underline for underlines, away from the corners. */
    private fun markerPixel(style: WordMarkerStyle, left: Int): Int =
        if (style == WordMarkerStyle.BOXES) pixel(view, left + 50, 100)
        else pixel(underlined, left + 50, horizontalUnderlineY(160f))

    private fun markerAlpha(target: WordBoxesView, style: WordMarkerStyle, left: Int): Int =
        Color.alpha(
            if (style == WordMarkerStyle.BOXES) pixel(target, left + 50, 100)
            else pixel(target, left + 50, horizontalUnderlineY(160f)),
        )

    private fun assertColor(expected: Int, pixel: Int) {
        assertEquals(expected, Color.rgb(Color.red(pixel), Color.green(pixel), Color.blue(pixel)))
    }

    @Test fun `markers draw only for colored boxes and setOutlined restricts them`() {
        val red = Color.rgb(250, 10, 20)
        val blue = Color.rgb(10, 20, 250)
        for (style in styles) {
            val target = viewFor(style)
            target.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
            assertEquals("$style: no highlight color means no marker", 0, markerAlpha(target, style, 100))
            assertEquals("$style: no highlight color means no marker", 0, markerAlpha(target, style, 400))

            target.setHighlights(mapOf(0 to red, 1 to blue))
            assertTrue("$style", markerAlpha(target, style, 100) > 0)
            assertTrue("$style", markerAlpha(target, style, 400) > 0)

            target.setOutlined(setOf(1))
            assertEquals("$style: the other word's marker is hidden", 0, markerAlpha(target, style, 100))
            assertTrue("$style: the named word keeps its own", markerAlpha(target, style, 400) > 0)
            assertEquals(listOf("world"), target.outlinedBoxes.map { it.surface })

            target.setOutlined(null)
            assertTrue(markerAlpha(target, style, 100) > 0)
            assertTrue(markerAlpha(target, style, 400) > 0)
        }
    }

    @Test fun `markers use each box's own color and setBoxes clears them`() {
        val red = Color.rgb(250, 10, 20)
        val blue = Color.rgb(10, 20, 250)
        for (style in styles) {
            val target = viewFor(style)
            target.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
            target.setHighlights(mapOf(0 to red, 1 to blue))

            assertColor(red, markerPixel(style, 100))
            assertColor(blue, markerPixel(style, 400))

            target.setOutlined(setOf(1))
            assertEquals("$style: hidden marker hides with its highlight", 0, markerAlpha(target, style, 100))
            assertColor(blue, markerPixel(style, 400))

            target.setOutlined(null)
            target.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
            assertEquals("$style: setBoxes clears highlights", 0, markerAlpha(target, style, 100))
            assertEquals("$style: setBoxes clears highlights", 0, markerAlpha(target, style, 400))
        }
    }

    @Test fun `box style strokes the frame while underline sits on the bottom edge and neither fills the middle`() {
        view.setBoxes(listOf(word(100f, "hello")))
        view.setHighlights(mapOf(0 to Color.RED))
        val bmp = render(view)
        assertTrue("the top edge is stroked", Color.alpha(bmp.getPixel(150, 100)) > 0)
        assertTrue("the left edge is stroked", Color.alpha(bmp.getPixel(100, 130)) > 0)
        assertEquals("the top is not an underline", 0, Color.alpha(bmp.getPixel(150, horizontalUnderlineY(100f))))
        assertEquals("the middle of the box is clear", 0, Color.alpha(bmp.getPixel(150, 130)))

        underlined.setBoxes(listOf(word(100f, "hello")))
        underlined.setHighlights(mapOf(0 to Color.RED))
        val line = render(underlined)
        val y = horizontalUnderlineY(160f)
        assertTrue("the underline is drawn", Color.alpha(line.getPixel(150, y)) > 0)
        assertEquals("the top edge is not stroked", 0, Color.alpha(line.getPixel(150, 100)))
        assertEquals("the left edge is not stroked", 0, Color.alpha(line.getPixel(100, 130)))
        assertEquals("the middle of the box is clear", 0, Color.alpha(line.getPixel(150, 130)))
    }

    @Test fun `highlight leaves hidden markers hidden and spotlights the active box in either style`() {
        val scrim = WordBoxesView.SPOTLIGHT_SCRIM_ALPHA
        for (style in styles) {
            val target = viewFor(style)
            target.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
            target.setHighlights(mapOf(0 to Color.RED, 1 to Color.BLUE))
            target.setOutlined(setOf(1))
            target.setHighlight(1)

            assertEquals("$style: only the scrim over the hidden marker", scrim, markerAlpha(target, style, 100))
            assertTrue("$style: lit marker over the scrim", markerAlpha(target, style, 400) > scrim)
        }
        val bmp = render(view)
        assertEquals("the spotlight leaves the word's interior clear", 0, Color.alpha(bmp.getPixel(450, 130)))
        assertEquals("outside the spotlight is dimmed", scrim, Color.alpha(bmp.getPixel(50, 50)))
        var glowOverScrim = false
        val y = floor(100f - 5f * density).toInt()
        for (x in 420..480) {
            if (Color.alpha(bmp.getPixel(x, y)) > scrim) glowOverScrim = true
        }
        assertTrue("the box glow lies over the scrim outside the box", glowOverScrim)
    }

    @Test fun `fallback palette draws the accent marker for every box and setOutlined restricts it`() {
        for (style in styles) {
            val target = viewFor(style)
            target.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
            target.setHighlights(emptyMap(), paletteActive = false)

            assertColor(accent, markerPixel(style, 100))
            assertColor(accent, markerPixel(style, 400))

            target.setOutlined(setOf(1))
            assertEquals("$style: hidden fallback marker", 0, markerAlpha(target, style, 100))
            assertColor(accent, markerPixel(style, 400))

            target.setHighlight(1)
            val scrim = WordBoxesView.SPOTLIGHT_SCRIM_ALPHA
            assertEquals("$style: hidden fallback marker is only dimmed", scrim, markerAlpha(target, style, 100))
            assertTrue("$style: lit fallback marker draws over the scrim", markerAlpha(target, style, 400) > scrim)
        }
    }

    @Test fun `active palette draws only colored boxes and active neutral draws nothing`() {
        val red = Color.rgb(250, 10, 20)
        for (style in styles) {
            val target = viewFor(style)
            target.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
            target.setHighlights(emptyMap(), paletteActive = true)
            assertEquals("$style: neutral active draws nothing", 0, markerAlpha(target, style, 100))
            assertEquals("$style: neutral active draws nothing", 0, markerAlpha(target, style, 400))

            target.setHighlights(mapOf(0 to red), paletteActive = true)
            assertColor(red, markerPixel(style, 100))
            assertEquals("$style: unstyled neutral box draws nothing", 0, markerAlpha(target, style, 400))
        }
    }

    // ── underline geometry ───────────────────────────────────────────────

    @Test fun `a narrow or short token still draws an underline`() {
        underlined.setBoxes(listOf(
            TapLookupGeometry.WordBox(0, 0, 0, "i", RectF(300f, 100f, 306f, 106f)),
        ))
        underlined.setHighlights(mapOf(0 to Color.RED))
        val bmp = render(underlined)
        val x = 303
        val y = horizontalUnderlineY(106f)
        assertTrue("tiny token's underline is drawn", Color.alpha(bmp.getPixel(x, y)) > 0)
    }

    @Test fun `a vertical column draws its underline down the right edge`() {
        underlined.setBoxes(listOf(
            TapLookupGeometry.WordBox(
                0, 0, 0, "縦", RectF(100f, 100f, 150f, 200f), vertical = true,
            ),
        ))
        underlined.setHighlights(mapOf(0 to Color.RED))
        val bmp = render(underlined)
        val x = verticalUnderlineX(150f)
        assertTrue("vertical underline is drawn at the right edge", Color.alpha(bmp.getPixel(x, 150)) > 0)
        assertEquals("the left edge is not stroked", 0, Color.alpha(bmp.getPixel(100, 150)))
        assertEquals("the top edge is not stroked", 0, Color.alpha(bmp.getPixel(125, 100)))
        assertEquals("the box interior stays clear", 0, Color.alpha(bmp.getPixel(125, 150)))
    }

    @Test fun `a slanted word's underline turns with its box`() {
        val box = TapLookupGeometry.WordBox(
            0, 0, 0, "slanted", RectF(100f, 100f, 200f, 160f),
            angleDeg = 20f, pivotX = 150f, pivotY = 130f,
        )
        underlined.setBoxes(listOf(box))
        underlined.setHighlights(mapOf(0 to Color.RED))
        val bmp = render(underlined)
        val rad = Math.toRadians(20.0)
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val dy = (160f - WordBoxesView.UNDERLINE_OFFSET_DP * density) - 130f
        val x = (150f - dy * s).toInt()
        val y = (130f + dy * c).toInt()
        var maxAlpha = 0
        for (ox in -1..1) for (oy in -1..1) {
            maxAlpha = maxOf(maxAlpha, Color.alpha(bmp.getPixel(x + ox, y + oy)))
        }
        assertTrue("slanted underline is drawn along the turned bottom edge", maxAlpha > 0)
        assertEquals("the top edge is not stroked", 0, Color.alpha(bmp.getPixel(150, 100)))
    }
}
