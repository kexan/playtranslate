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

    /** The drawn pixel on the top edge of the box starting at [left], at its
     *  middle, away from the rounded corners. */
    private fun edgePixel(target: WordBoxesView, left: Int): Int =
        pixel(target, left + 50, 100)

    private fun edgeAlpha(target: WordBoxesView, left: Int): Int =
        Color.alpha(edgePixel(target, left))

    /** The drawn pixel on the bottom underline of the box starting at
     *  [left], at its middle, away from the rounded ends. */
    private fun underlinePixel(target: WordBoxesView, left: Int): Int =
        pixel(target, left + 50, horizontalUnderlineY(160f))

    private fun underlineAlpha(target: WordBoxesView, left: Int): Int =
        Color.alpha(underlinePixel(target, left))

    private fun assertColor(expected: Int, pixel: Int) {
        assertEquals(expected, Color.rgb(Color.red(pixel), Color.green(pixel), Color.blue(pixel)))
    }

    @Test fun `box and underline geometry constants are the agreed values`() {
        assertEquals(4f, WordBoxesView.BOX_RADIUS_DP)
        assertEquals(2f, WordBoxesView.BOX_STROKE_DP)
        assertEquals(2.5f, WordBoxesView.UNDERLINE_STROKE_DP)
        assertEquals(2.5f, WordBoxesView.UNDERLINE_OFFSET_DP)
        assertEquals(1.5f, WordBoxesView.UNDERLINE_END_INSET_DP)
    }

    @Test fun `boxes is the default style and an explicit underline view records it`() {
        assertEquals(WordMarkerStyle.BOXES, view.markerStyle)
        assertEquals(WordMarkerStyle.BOXES, WordBoxesView(ctx, WordMarkerStyle.BOXES).markerStyle)
        assertEquals(WordMarkerStyle.UNDERLINE, underlined.markerStyle)
    }

    // ── boxes (default) ──────────────────────────────────────────────────

    @Test fun `boxes style draws outlines only for colored boxes and setOutlined restricts them`() {
        val red = Color.rgb(250, 10, 20)
        val blue = Color.rgb(10, 20, 250)
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        assertEquals("no highlight color means no box", 0, edgeAlpha(view, 100))
        assertEquals("no highlight color means no box", 0, edgeAlpha(view, 400))

        view.setHighlights(mapOf(0 to red, 1 to blue))
        assertTrue(edgeAlpha(view, 100) > 0)
        assertTrue(edgeAlpha(view, 400) > 0)

        view.setOutlined(setOf(1))
        assertEquals("the other word's box is hidden", 0, edgeAlpha(view, 100))
        assertTrue("the named word keeps its own", edgeAlpha(view, 400) > 0)
        assertEquals(listOf("world"), view.outlinedBoxes.map { it.surface })

        view.setOutlined(null)
        assertTrue(edgeAlpha(view, 100) > 0)
        assertTrue(edgeAlpha(view, 400) > 0)
    }

    @Test fun `boxes style strokes the box frame and leaves its middle clear`() {
        view.setBoxes(listOf(word(100f, "hello")))
        view.setHighlights(mapOf(0 to Color.RED))
        val bmp = render(view)
        assertTrue("the top edge is stroked", Color.alpha(bmp.getPixel(150, 100)) > 0)
        assertTrue("the left edge is stroked", Color.alpha(bmp.getPixel(100, 130)) > 0)
        assertEquals("the top is not an underline", 0, Color.alpha(bmp.getPixel(150, horizontalUnderlineY(100f))))
        assertEquals("the middle of the box is clear", 0, Color.alpha(bmp.getPixel(150, 130)))
    }

    @Test fun `boxes style uses each box's own color and setBoxes clears them`() {
        val red = Color.rgb(250, 10, 20)
        val blue = Color.rgb(10, 20, 250)
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setHighlights(mapOf(0 to red, 1 to blue))

        assertColor(red, edgePixel(view, 100))
        assertColor(blue, edgePixel(view, 400))

        view.setOutlined(setOf(1))
        assertEquals("the hidden box's highlight is hidden with it", 0, edgeAlpha(view, 100))
        assertColor(blue, edgePixel(view, 400))

        view.setOutlined(null)
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        assertEquals("setBoxes clears highlights to no box", 0, edgeAlpha(view, 100))
        assertEquals(0, edgeAlpha(view, 400))
    }

    @Test fun `boxes style highlight leaves hidden outlines hidden and spotlights the active box`() {
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setHighlights(mapOf(0 to Color.RED, 1 to Color.BLUE))
        view.setOutlined(setOf(1))

        view.setHighlight(1)

        // The scrim dims the game over the other word; its edge carries the
        // scrim's black, not the highlight stroke.
        val scrim = WordBoxesView.SPOTLIGHT_SCRIM_ALPHA
        assertEquals("only the scrim over the hidden outline", scrim, edgeAlpha(view, 100))
        assertTrue("the highlighted word's stroke over the scrim", edgeAlpha(view, 400) > scrim)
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

    @Test fun `fallback palette draws the accent marker for every box in boxes style and setOutlined still restricts it`() {
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setHighlights(emptyMap(), paletteActive = false)

        assertColor(accent, edgePixel(view, 100))
        assertColor(accent, edgePixel(view, 400))

        view.setOutlined(setOf(1))
        assertEquals("the other word's fallback marker is hidden", 0, edgeAlpha(view, 100))
        assertColor(accent, edgePixel(view, 400))
    }

    @Test fun `fallback palette draws the accent marker for every box in underline style`() {
        underlined.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        underlined.setHighlights(emptyMap(), paletteActive = false)

        assertColor(accent, underlinePixel(underlined, 100))
        assertColor(accent, underlinePixel(underlined, 400))
    }

    @Test fun `active palette with neutral colors draws no marker in either style`() {
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setHighlights(emptyMap(), paletteActive = true)
        assertEquals(0, edgeAlpha(view, 100))
        assertEquals(0, edgeAlpha(view, 400))

        underlined.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        underlined.setHighlights(emptyMap(), paletteActive = true)
        assertEquals(0, underlineAlpha(underlined, 100))
        assertEquals(0, underlineAlpha(underlined, 400))
    }

    @Test fun `active palette draws only the colored boxes`() {
        val red = Color.rgb(250, 10, 20)
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setHighlights(mapOf(0 to red), paletteActive = true)

        assertColor(red, edgePixel(view, 100))
        assertEquals("an unstyled neutral box draws nothing", 0, edgeAlpha(view, 400))
    }

    @Test fun `fallback palette keeps the spotlight and glow working on a box`() {
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setHighlights(emptyMap(), paletteActive = false)
        view.setOutlined(setOf(1))
        view.setHighlight(1)

        val scrim = WordBoxesView.SPOTLIGHT_SCRIM_ALPHA
        assertEquals("the hidden fallback marker is only dimmed", scrim, edgeAlpha(view, 100))
        assertTrue("the lit fallback marker draws over the scrim", edgeAlpha(view, 400) > scrim)
    }

    // ── underline ────────────────────────────────────────────────────────

    @Test fun `underline style draws underlines only for colored boxes and setOutlined restricts them`() {
        val red = Color.rgb(250, 10, 20)
        val blue = Color.rgb(10, 20, 250)
        underlined.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        assertEquals("no highlight color means no underline", 0, underlineAlpha(underlined, 100))
        assertEquals("no highlight color means no underline", 0, underlineAlpha(underlined, 400))

        underlined.setHighlights(mapOf(0 to red, 1 to blue))
        assertTrue(underlineAlpha(underlined, 100) > 0)
        assertTrue(underlineAlpha(underlined, 400) > 0)

        underlined.setOutlined(setOf(1))
        assertEquals("the other word's underline is hidden", 0, underlineAlpha(underlined, 100))
        assertTrue("the named word keeps its own", underlineAlpha(underlined, 400) > 0)
        assertEquals(listOf("world"), underlined.outlinedBoxes.map { it.surface })

        underlined.setOutlined(null)
        assertTrue(underlineAlpha(underlined, 100) > 0)
        assertTrue(underlineAlpha(underlined, 400) > 0)
    }

    @Test fun `underline style draws at the bottom edge, not around the box frame`() {
        underlined.setBoxes(listOf(word(100f, "hello")))
        underlined.setHighlights(mapOf(0 to Color.RED))
        val bmp = render(underlined)
        val y = horizontalUnderlineY(160f)
        assertTrue("the underline is drawn", Color.alpha(bmp.getPixel(150, y)) > 0)
        assertEquals("the top edge is not stroked", 0, Color.alpha(bmp.getPixel(150, 100)))
        assertEquals("the left edge is not stroked", 0, Color.alpha(bmp.getPixel(100, 130)))
        assertEquals("the middle of the box is clear", 0, Color.alpha(bmp.getPixel(150, 130)))
    }

    @Test fun `underline style uses each box's own color and setBoxes clears them`() {
        val red = Color.rgb(250, 10, 20)
        val blue = Color.rgb(10, 20, 250)
        underlined.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        underlined.setHighlights(mapOf(0 to red, 1 to blue))

        assertColor(red, underlinePixel(underlined, 100))
        assertColor(blue, underlinePixel(underlined, 400))

        underlined.setOutlined(setOf(1))
        assertEquals("the hidden box's highlight is hidden with it", 0, underlineAlpha(underlined, 100))
        assertColor(blue, underlinePixel(underlined, 400))

        underlined.setOutlined(null)
        underlined.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        assertEquals("setBoxes clears highlights to no underline", 0, underlineAlpha(underlined, 100))
        assertEquals(0, underlineAlpha(underlined, 400))
    }

    @Test fun `underline style highlight leaves hidden underlines hidden`() {
        underlined.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        underlined.setHighlights(mapOf(0 to Color.RED, 1 to Color.BLUE))
        underlined.setOutlined(setOf(1))

        underlined.setHighlight(1)

        val scrim = WordBoxesView.SPOTLIGHT_SCRIM_ALPHA
        assertEquals("only the scrim over the hidden underline", scrim, underlineAlpha(underlined, 100))
        assertTrue("the highlighted word's underline over the scrim", underlineAlpha(underlined, 400) > scrim)
    }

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
