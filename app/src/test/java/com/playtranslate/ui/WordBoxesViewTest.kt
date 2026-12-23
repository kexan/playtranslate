package com.playtranslate.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.overlayThemedContext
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
 * What [WordBoxesView] draws of its words: rounded underlines at each box's
 * bottom (or right) edge, every one or only those it was told to keep
 * ([WordBoxesView.setOutlined]), as while a word's card is up. Words on one
 * line are drawn into a bitmap and read on their underlines, not on the box
 * frame around them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WordBoxesViewTest {

    private val ctx: Context = overlayThemedContext(ApplicationProvider.getApplicationContext())
    private val view = WordBoxesView(ctx)
    private val density = ctx.resources.displayMetrics.density

    private fun word(left: Float, surface: String) =
        TapLookupGeometry.WordBox(0, 0, 0, surface, RectF(left, 100f, left + 100f, 160f))

    private fun render(): Bitmap {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 800, 600)
        val bmp = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        return bmp
    }

    private fun pixel(x: Int, y: Int): Int = render().getPixel(x, y)

    private fun horizontalUnderlineY(bottom: Float): Int =
        floor(bottom - WordBoxesView.UNDERLINE_OFFSET_DP * density).toInt()

    private fun verticalUnderlineX(right: Float): Int =
        floor(right - WordBoxesView.UNDERLINE_OFFSET_DP * density).toInt()

    /** The drawn pixel on the bottom underline of the box starting at
     *  [left], at its middle, away from the rounded ends. */
    private fun underlinePixel(left: Int): Int =
        pixel(left + 50, horizontalUnderlineY(160f))

    private fun underlineAlpha(left: Int): Int = Color.alpha(underlinePixel(left))

    @Test fun `underline geometry constants are the agreed values`() {
        assertEquals(4f, WordBoxesView.BOX_RADIUS_DP)
        assertEquals(2.5f, WordBoxesView.UNDERLINE_STROKE_DP)
        assertEquals(2.5f, WordBoxesView.UNDERLINE_OFFSET_DP)
        assertEquals(1.5f, WordBoxesView.UNDERLINE_END_INSET_DP)
    }

    @Test fun `only highlighted boxes draw underlines, and setOutlined restricts them`() {
        val red = Color.RED
        val blue = Color.BLUE
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        assertEquals("no highlight color means no underline", 0, underlineAlpha(100))
        assertEquals("no highlight color means no underline", 0, underlineAlpha(400))

        view.setHighlights(mapOf(0 to red, 1 to blue))
        assertTrue(underlineAlpha(100) > 0)
        assertTrue(underlineAlpha(400) > 0)

        view.setOutlined(setOf(1))
        assertEquals("the other word's underline is hidden", 0, underlineAlpha(100))
        assertTrue("the named word keeps its own", underlineAlpha(400) > 0)
        assertEquals(listOf("world"), view.outlinedBoxes.map { it.surface })

        view.setOutlined(null)
        assertTrue(underlineAlpha(100) > 0)
        assertTrue(underlineAlpha(400) > 0)
    }

    @Test fun `a word is underlined at its bottom edge, not boxed around its frame`() {
        view.setBoxes(listOf(word(100f, "hello")))
        view.setHighlights(mapOf(0 to Color.RED))
        val bmp = render()
        val y = horizontalUnderlineY(160f)
        assertTrue("the underline is drawn", Color.alpha(bmp.getPixel(150, y)) > 0)
        assertEquals("the top edge is not stroked", 0, Color.alpha(bmp.getPixel(150, 100)))
        assertEquals("the left edge is not stroked", 0, Color.alpha(bmp.getPixel(100, 130)))
        assertEquals("the middle of the box is clear", 0, Color.alpha(bmp.getPixel(150, 130)))
    }

    @Test fun `a highlight on an underlined word leaves the hidden underlines hidden`() {
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setHighlights(mapOf(0 to Color.RED, 1 to Color.BLUE))
        view.setOutlined(setOf(1))

        view.setHighlight(1)

        // The scrim dims the game over the other word; its underline carries
        // the scrim's black, not the accent stroke.
        val scrim = WordBoxesView.SPOTLIGHT_SCRIM_ALPHA
        assertEquals("only the scrim over the hidden underline", scrim, underlineAlpha(100))
        assertTrue("the highlighted word's underline over the scrim", underlineAlpha(400) > scrim)
    }

    @Test fun `per-box highlights underline each word with its own color and setBoxes clears them`() {
        val red = Color.rgb(250, 10, 20)
        val blue = Color.rgb(10, 20, 250)
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setHighlights(mapOf(0 to red, 1 to blue))

        val first = underlinePixel(100)
        assertEquals(red, Color.rgb(Color.red(first), Color.green(first), Color.blue(first)))
        val second = underlinePixel(400)
        assertEquals(blue, Color.rgb(Color.red(second), Color.green(second), Color.blue(second)))

        view.setOutlined(setOf(1))
        assertEquals("the hidden box's highlight is hidden with it", 0, underlineAlpha(100))
        val kept = underlinePixel(400)
        assertEquals(blue, Color.rgb(Color.red(kept), Color.green(kept), Color.blue(kept)))

        view.setOutlined(null)
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        assertEquals("setBoxes clears highlights to no underline", 0, underlineAlpha(100))
    }

    @Test fun `a narrow or short token still draws an underline`() {
        view.setBoxes(listOf(
            TapLookupGeometry.WordBox(0, 0, 0, "i", RectF(300f, 100f, 306f, 106f)),
        ))
        view.setHighlights(mapOf(0 to Color.RED))
        val bmp = render()
        val x = 303
        val y = horizontalUnderlineY(106f)
        assertTrue("tiny token's underline is drawn", Color.alpha(bmp.getPixel(x, y)) > 0)
    }

    @Test fun `a vertical column draws its underline down the right edge`() {
        view.setBoxes(listOf(
            TapLookupGeometry.WordBox(
                0, 0, 0, "縦", RectF(100f, 100f, 150f, 200f), vertical = true,
            ),
        ))
        view.setHighlights(mapOf(0 to Color.RED))
        val bmp = render()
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
        view.setBoxes(listOf(box))
        view.setHighlights(mapOf(0 to Color.RED))
        val bmp = render()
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
