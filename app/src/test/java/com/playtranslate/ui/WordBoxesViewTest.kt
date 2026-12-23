package com.playtranslate.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.overlayThemedContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * What [WordBoxesView] draws of its boxes' outlines: every box's, or only
 * those it was told to keep ([WordBoxesView.setOutlined]), as while a
 * word's card is up. Two words on one line, drawn into a bitmap and read
 * on each box's top edge.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WordBoxesViewTest {

    private val ctx: Context = overlayThemedContext(ApplicationProvider.getApplicationContext())
    private val view = WordBoxesView(ctx)

    private fun word(left: Float, surface: String) =
        TapLookupGeometry.WordBox(0, 0, 0, surface, RectF(left, 100f, left + 100f, 160f))

    /** The drawn pixel on the top edge of the box starting at [left], at
     *  its middle, away from the rounded corners. */
    private fun edgePixel(left: Int): Int {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 800, 600)
        val bmp = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        return bmp.getPixel(left + 50, 100)
    }

    /** The alpha drawn on the top edge of the box starting at [left], at
     *  its middle, away from the rounded corners. */
    private fun edgeAlpha(left: Int): Int = Color.alpha(edgePixel(left))

    @Test fun `box corners use the agreed radius and stroke`() {
        assertEquals(4f, WordBoxesView.BOX_RADIUS_DP)
        assertEquals(2f, WordBoxesView.BOX_STROKE_DP)
    }

    @Test fun `every box is outlined until some are named, then only those, and every box again for none`() {
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        assertTrue(edgeAlpha(100) > 0)
        assertTrue(edgeAlpha(400) > 0)

        view.setOutlined(setOf(1))
        assertEquals("the other word's outline is hidden", 0, edgeAlpha(100))
        assertTrue("the named word keeps its own", edgeAlpha(400) > 0)
        assertEquals(listOf("world"), view.outlinedBoxes.map { it.surface })

        view.setOutlined(null)
        assertTrue(edgeAlpha(100) > 0)
        assertTrue(edgeAlpha(400) > 0)
    }

    @Test fun `a highlight on an outlined word leaves the hidden outlines hidden`() {
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        view.setOutlined(setOf(1))

        view.setHighlight(1)

        // The scrim dims the game over the other word; its edge carries the
        // scrim's black, not the accent stroke.
        val scrim = WordBoxesView.SPOTLIGHT_SCRIM_ALPHA
        assertEquals("only the scrim over the hidden outline", scrim, edgeAlpha(100))
        assertTrue("the highlighted word's stroke over the scrim", edgeAlpha(400) > scrim)
    }

    @Test fun `per-box highlights stroke each box with its own color and setBoxes clears them`() {
        val red = Color.rgb(250, 10, 20)
        val blue = Color.rgb(10, 20, 250)
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        val defaultPixel = edgePixel(100).let { Color.rgb(Color.red(it), Color.green(it), Color.blue(it)) }
        view.setHighlights(mapOf(0 to red, 1 to blue))

        val first = edgePixel(100)
        assertEquals(red, Color.rgb(Color.red(first), Color.green(first), Color.blue(first)))
        val second = edgePixel(400)
        assertEquals(blue, Color.rgb(Color.red(second), Color.green(second), Color.blue(second)))

        view.setOutlined(setOf(1))
        assertEquals("the hidden box's highlight is hidden with it", 0, edgeAlpha(100))
        val kept = edgePixel(400)
        assertEquals(blue, Color.rgb(Color.red(kept), Color.green(kept), Color.blue(kept)))

        view.setOutlined(null)
        view.setBoxes(listOf(word(100f, "hello"), word(400f, "world")))
        val cleared = edgePixel(100)
        assertEquals(
            "setBoxes resets highlights to the default accent",
            defaultPixel,
            Color.rgb(Color.red(cleared), Color.green(cleared), Color.blue(cleared)),
        )
    }
}
