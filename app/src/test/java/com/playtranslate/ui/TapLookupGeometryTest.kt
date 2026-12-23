package com.playtranslate.ui

import android.graphics.Rect
import android.graphics.RectF
import com.playtranslate.OcrManager
import com.playtranslate.language.TextOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The tap-to-lookup boxes ([TapLookupGeometry]): one per token, along the
 * line from the drag lens's own placement ([DragLookupController.placeTokensOnLine])
 * and across it from the line; which box a tap lands on; which top corner
 * the X takes. Runs under Robolectric for [Rect] and [RectF].
 */
@RunWith(RobolectricTestRunner::class)
class TapLookupGeometryTest {

    private val pad = 3f
    private val gap = 2f

    private val boxPad = WordLookupSession.BOX_PAD_DP
    private val boxPadY = WordLookupSession.BOX_PAD_Y_DP
    private val boxGap = WordLookupSession.BOX_GAP_DP

    /** Uniform symbols for the non-space characters of [text], [w] px each
     *  from [left], on a horizontal line [top]..[bottom]. */
    private fun horizontal(text: String, left: Int = 100, w: Int = 10, top: Int = 50, bottom: Int = 70) =
        OcrManager.OcrLine(
            text = text,
            bounds = Rect(left, top, left + text.length * w, bottom),
            symbols = text.mapIndexedNotNull { i, ch ->
                if (ch == ' ') null
                else OcrManager.SymbolBox(ch.toString(), Rect(left + i * w, top, left + (i + 1) * w, bottom), i)
            },
        )

    @Test fun `an upright line's boxes span each word across the line, grown by the pad`() {
        val line = horizontal("hello world")
        val boxes = TapLookupGeometry.wordBoxes(line, 0, listOf("hello", "world"), pad, gap)

        assertEquals(2, boxes.size)
        // "hello" is chars 0..4 (100..150), "world" chars 6..10 (160..210);
        // the space leaves room for the full pad on both sides.
        assertEquals(RectF(97f, 47f, 153f, 73f), boxes[0].rect)
        assertEquals(RectF(157f, 47f, 213f, 73f), boxes[1].rect)
        assertEquals(listOf(0, 1), boxes.map { it.tokenIndex })
        assertEquals(listOf(0, 6), boxes.map { it.charOffset })
        assertEquals(listOf("hello", "world"), boxes.map { it.surface })
    }

    @Test fun `touching words meet at their shared boundary and keep their full extents`() {
        // Unspaced: 日本 (0..1) then 語 (2): 100..120 and 120..130.
        val line = horizontal("日本語")
        val boxes = TapLookupGeometry.wordBoxes(line, 0, listOf("日本", "語"), pad, gap)

        assertEquals(120f, boxes[0].rect.right)
        assertEquals(120f, boxes[1].rect.left)
        assertEquals("the outer edges keep the pad", 97f, boxes[0].rect.left)
        assertEquals(133f, boxes[1].rect.right)
        assertTrue("the first box covers its whole token", boxes[0].rect.left <= 100f && boxes[0].rect.right >= 120f)
        assertTrue("the second box covers its whole token", boxes[1].rect.left <= 120f && boxes[1].rect.right >= 130f)
    }

    @Test fun `a line laid out right to left boxes its touching words by screen order`() {
        // Token 0 on the right, token 1 on its left, touching.
        val line = OcrManager.OcrLine(
            text = "ab",
            bounds = Rect(100, 0, 140, 20),
            symbols = listOf(
                OcrManager.SymbolBox("a", Rect(120, 0, 140, 20), 0),
                OcrManager.SymbolBox("b", Rect(100, 0, 120, 20), 1),
            ),
        )
        val boxes = TapLookupGeometry.wordBoxes(line, 0, listOf("a", "b"), pad, gap)

        assertEquals(RectF(120f, -3f, 143f, 23f), boxes[0].rect)
        assertEquals(RectF(97f, -3f, 120f, 23f), boxes[1].rect)
        assertEquals("the boxes meet at the shared boundary", boxes[1].rect.right, boxes[0].rect.left)
    }

    @Test fun `without symbols the boxes divide the line by its characters`() {
        val line = OcrManager.OcrLine(text = "ab cd", bounds = Rect(0, 0, 50, 10))
        val boxes = TapLookupGeometry.wordBoxes(line, 2, listOf("ab", "cd"), pad, gap)

        assertEquals(RectF(-3f, -3f, 23f, 13f), boxes[0].rect)
        assertEquals(RectF(27f, -3f, 53f, 13f), boxes[1].rect)
        assertEquals(listOf(2, 2), boxes.map { it.lineIndex })
    }

    @Test fun `Definitions boxes use the horizontal pad across and the vertical pad down`() {
        val line = horizontal("hello world")
        val boxes = TapLookupGeometry.wordBoxes(
            line, 0, listOf("hello", "world"),
            padPx = boxPad, gapPx = boxGap, padYPx = boxPadY,
        )

        // "hello" is chars 0..4 (100..150), "world" chars 6..10 (160..210).
        assertEquals(RectF(96f, 45f, 152.5f, 75f), boxes[0].rect)
        assertEquals(RectF(157.5f, 45f, 214f, 75f), boxes[1].rect)
        assertEquals(4f, 100f - boxes[0].rect.left)
        assertEquals(5f, 50f - boxes[0].rect.top)
        assertEquals(5f, boxes[1].rect.left - boxes[0].rect.right)
    }

    @Test fun `spaced tokens keep the desired gap and full pad when there is room`() {
        val line = horizontal("hello world")
        val boxes = TapLookupGeometry.wordBoxes(
            line, 0, listOf("hello", "world"),
            padPx = boxPad, gapPx = boxGap, padYPx = boxPadY,
        )

        assertEquals("full gap between the boxes", boxGap, boxes[1].rect.left - boxes[0].rect.right)
        assertEquals("left pad", boxPad, 100f - boxes[0].rect.left)
        assertEquals("right pad", boxPad, boxes[1].rect.right - 210f)
        assertEquals("top pad", boxPadY, 50f - boxes[0].rect.top)
        assertEquals("bottom pad", boxPadY, boxes[0].rect.bottom - 70f)
    }

    @Test fun `a token with less whitespace than the gap still encloses its full extent and does not overlap`() {
        // 2 px of whitespace between the tokens, less than the 5 dp gap.
        val line = OcrManager.OcrLine(
            text = "ab",
            bounds = Rect(0, 0, 22, 10),
            symbols = listOf(
                OcrManager.SymbolBox("a", Rect(0, 0, 10, 10), 0),
                OcrManager.SymbolBox("b", Rect(12, 0, 22, 10), 1),
            ),
        )
        val boxes = TapLookupGeometry.wordBoxes(
            line, 0, listOf("a", "b"),
            padPx = boxPad, gapPx = boxGap, padYPx = boxPadY,
        )

        assertEquals(RectF(-4f, -5f, 10f, 15f), boxes[0].rect)
        assertEquals(RectF(12f, -5f, 26f, 15f), boxes[1].rect)
        assertTrue("the box keeps the whole first token", boxes[0].rect.left <= 0f && boxes[0].rect.right >= 10f)
        assertTrue("the box keeps the whole second token", boxes[1].rect.left <= 12f && boxes[1].rect.right >= 22f)
        assertTrue("the boxes do not overlap", boxes[0].rect.right <= boxes[1].rect.left)
        assertEquals("the boxes keep the whitespace that is actually there", 2f, boxes[1].rect.left - boxes[0].rect.right)
    }

    @Test fun `Definitions boxes on touching CJK tokens enclose each token without cropping`() {
        val line = horizontal("日本語")
        val tokens = listOf("日本", "語")
        val boxes = TapLookupGeometry.wordBoxes(
            line, 0, tokens,
            padPx = boxPad, gapPx = boxGap, padYPx = boxPadY,
        )
        val placed = DragLookupController.placeTokensOnLine(line, tokens)

        assertEquals(2, boxes.size)
        for ((box, token) in boxes.zip(placed)) {
            assertTrue("${box.surface} left", box.rect.left <= token.start)
            assertTrue("${box.surface} right", box.rect.right >= token.end)
            assertTrue("${box.surface} top", box.rect.top <= line.bounds.top)
            assertTrue("${box.surface} bottom", box.rect.bottom >= line.bounds.bottom)
        }
        assertEquals(RectF(96f, 45f, 120f, 75f), boxes[0].rect)
        assertEquals(RectF(120f, 45f, 134f, 75f), boxes[1].rect)
        assertEquals("the boxes meet at the token boundary", 120f, boxes[0].rect.right)
        assertEquals(120f, boxes[1].rect.left)
    }

    @Test fun `Definitions boxes on a vertical column use the vertical pad along the flow and the horizontal pad across`() {
        val line = OcrManager.OcrLine(
            text = "日本語",
            bounds = Rect(200, 100, 220, 160),
            symbols = listOf(
                OcrManager.SymbolBox("日", Rect(200, 100, 220, 120), 0),
                OcrManager.SymbolBox("本", Rect(200, 120, 220, 140), 1),
                OcrManager.SymbolBox("語", Rect(200, 140, 220, 160), 2),
            ),
            orientation = TextOrientation.VERTICAL,
        )
        val tokens = listOf("日本", "語")
        val boxes = TapLookupGeometry.wordBoxes(
            line, 0, tokens,
            padPx = boxPad, gapPx = boxGap, padYPx = boxPadY,
        )
        val placed = DragLookupController.placeTokensOnLine(line, tokens)

        for ((box, token) in boxes.zip(placed)) {
            assertTrue("${box.surface} left", box.rect.left <= line.bounds.left)
            assertTrue("${box.surface} right", box.rect.right >= line.bounds.right)
            assertTrue("${box.surface} top", box.rect.top <= token.start)
            assertTrue("${box.surface} bottom", box.rect.bottom >= token.end)
        }
        assertEquals(RectF(196f, 95f, 224f, 140f), boxes[0].rect)
        assertEquals(RectF(196f, 140f, 224f, 165f), boxes[1].rect)
        assertEquals("the boxes meet at the token boundary", 140f, boxes[0].rect.bottom)
        assertEquals(140f, boxes[1].rect.top)
        assertTrue("an upright column's boxes are marked vertical", boxes.all { it.vertical })
    }

    @Test fun `Definitions boxes on a slanted line keep their flow and cross pads in the deskewed frame`() {
        val line = OcrManager.OcrLine(
            text = "ab",
            bounds = Rect(150, 70, 250, 130),
            angleDeg = 30f,
            orientedWidth = 100f,
            orientedHeight = 20f,
        )
        val tokens = listOf("a", "b")
        val boxes = TapLookupGeometry.wordBoxes(
            line, 0, tokens,
            padPx = boxPad, gapPx = boxGap, padYPx = boxPadY,
        )
        val placed = DragLookupController.placeTokensOnLine(line, tokens)
        val cx = line.bounds.exactCenterX()
        val cy = line.bounds.exactCenterY()

        for ((box, token) in boxes.zip(placed)) {
            assertTrue("${box.surface} left", box.rect.left <= cx + token.start)
            assertTrue("${box.surface} right", box.rect.right >= cx + token.end)
            assertTrue("${box.surface} top", box.rect.top <= cy - line.orientedHeight / 2f)
            assertTrue("${box.surface} bottom", box.rect.bottom >= cy + line.orientedHeight / 2f)
        }
        assertEquals(30f, boxes[0].angleDeg)
        assertTrue("a slanted box is not an upright vertical underline", boxes.none { it.vertical })
        assertEquals(RectF(146f, 85f, 200f, 115f), boxes[0].rect)
        assertEquals(RectF(200f, 85f, 254f, 115f), boxes[1].rect)
        assertEquals("the boxes meet at the token boundary", 200f, boxes[0].rect.right)
        assertEquals(200f, boxes[1].rect.left)
    }

    @Test fun `a narrow token keeps its full width even when narrower than the gap`() {
        // A 1 px token squeezed between two touching tokens: it keeps its
        // whole extent rather than shrinking to a sliver or intruding into a
        // neighbour.
        val line = OcrManager.OcrLine(
            text = "abc",
            bounds = Rect(0, 0, 30, 10),
            symbols = listOf(
                OcrManager.SymbolBox("a", Rect(0, 0, 10, 10), 0),
                OcrManager.SymbolBox("b", Rect(10, 0, 11, 10), 1),
                OcrManager.SymbolBox("c", Rect(11, 0, 30, 10), 2),
            ),
        )
        val boxes = TapLookupGeometry.wordBoxes(
            line, 0, listOf("a", "b", "c"),
            padPx = boxPad, gapPx = boxGap, padYPx = boxPadY,
        )
        assertTrue(boxes.all { it.rect.width() > 0f && it.rect.height() > 0f })
        assertEquals(RectF(-4f, -5f, 10f, 15f), boxes[0].rect)
        assertEquals(RectF(10f, -5f, 11f, 15f), boxes[1].rect)
        assertEquals(RectF(11f, -5f, 34f, 15f), boxes[2].rect)
    }

    @Test fun `a zero-width token still gets a sliver box`() {
        val line = OcrManager.OcrLine(
            text = "abc",
            bounds = Rect(0, 0, 30, 10),
            symbols = listOf(
                OcrManager.SymbolBox("a", Rect(0, 0, 10, 10), 0),
                OcrManager.SymbolBox("b", Rect(10, 0, 10, 10), 1),
                OcrManager.SymbolBox("c", Rect(10, 0, 30, 10), 2),
            ),
        )
        val boxes = TapLookupGeometry.wordBoxes(
            line, 0, listOf("a", "b", "c"),
            padPx = boxPad, gapPx = boxGap, padYPx = boxPadY,
        )

        assertTrue(boxes.all { it.rect.width() > 0f && it.rect.height() > 0f })
        assertEquals(RectF(9.5f, -5f, 10.5f, 15f), boxes[1].rect)
    }

    @Test fun `the Definitions box spacing constants are the agreed values`() {
        assertEquals(4f, WordLookupSession.BOX_PAD_DP)
        assertEquals(5f, WordLookupSession.BOX_PAD_Y_DP)
        assertEquals(5f, WordLookupSession.BOX_GAP_DP)
    }

    @Test fun `a vertical line's boxes span each word down the column, across its width`() {
        val line = OcrManager.OcrLine(
            text = "日本語",
            bounds = Rect(200, 100, 220, 160),
            symbols = (0 until 3).map { i ->
                OcrManager.SymbolBox("日本語"[i].toString(), Rect(200, 100 + i * 20, 220, 120 + i * 20), i)
            },
            orientation = TextOrientation.VERTICAL,
        )
        val boxes = TapLookupGeometry.wordBoxes(line, 0, listOf("日本", "語"), pad, gap)

        assertEquals(RectF(197f, 97f, 223f, 140f), boxes[0].rect)
        assertEquals(RectF(197f, 140f, 223f, 163f), boxes[1].rect)
        assertTrue("an upright column's boxes are marked vertical", boxes.all { it.vertical })
    }

    @Test fun `a slanted line's boxes sit in its deskewed frame, turned by its angle about its centre`() {
        // A 30-degree line, centre (200, 100), 100 wide and 20 tall in its own
        // frame; no symbols, so each of the two 1-char tokens spans half.
        val line = OcrManager.OcrLine(
            text = "ab",
            bounds = Rect(150, 70, 250, 130),
            angleDeg = 30f,
            orientedWidth = 100f,
            orientedHeight = 20f,
        )
        val boxes = TapLookupGeometry.wordBoxes(line, 0, listOf("a", "b"), pad, gap)

        assertEquals(30f, boxes[0].angleDeg)
        assertEquals(200f, boxes[0].pivotX)
        assertEquals(100f, boxes[0].pivotY)
        assertEquals(RectF(147f, 87f, 200f, 113f), boxes[0].rect)
        assertEquals(RectF(200f, 87f, 253f, 113f), boxes[1].rect)

        // A point on the baseline 25 px along from the centre lands in "b".
        val rad = Math.toRadians(30.0)
        val x = (200 + 25 * Math.cos(rad)).toFloat()
        val y = (100 + 25 * Math.sin(rad)).toFloat()
        assertEquals(1, TapLookupGeometry.hitTest(boxes, x, y, slopPx = 0f))
        // The bounds of a turned box contain its turned corners.
        val b = boxes[1].screenBounds()
        assertTrue(b.width() > boxes[1].rect.width())
    }

    @Test fun `every box's centre resolves, through the drag's own finger match, to that box's token`() {
        val lines = listOf(
            horizontal("hello world"),
            OcrManager.OcrLine(text = "ab cd", bounds = Rect(0, 0, 50, 10)),
            OcrManager.OcrLine(
                text = "日本語",
                bounds = Rect(200, 100, 220, 160),
                orientation = TextOrientation.VERTICAL,
            ),
            OcrManager.OcrLine(
                text = "ab", bounds = Rect(150, 70, 250, 130),
                angleDeg = 30f, orientedWidth = 100f, orientedHeight = 20f,
            ),
        )
        val tokens = listOf(listOf("hello", "world"), listOf("ab", "cd"), listOf("日本", "語"), listOf("a", "b"))
        for ((i, line) in lines.withIndex()) {
            val placed = DragLookupController.placeTokensOnLine(line, tokens[i])
            for (box in TapLookupGeometry.wordBoxes(line, i, tokens[i], pad, gap)) {
                // The box's centre, back on screen.
                val c = box.rect
                val rad = Math.toRadians(box.angleDeg.toDouble())
                val dx = c.centerX() - box.pivotX
                val dy = c.centerY() - box.pivotY
                val x = if (box.angleDeg == 0f) c.centerX() else (box.pivotX + dx * Math.cos(rad) - dy * Math.sin(rad)).toFloat()
                val y = if (box.angleDeg == 0f) c.centerY() else (box.pivotY + dx * Math.sin(rad) + dy * Math.cos(rad)).toFloat()
                val match = DragLookupController.closestPlacedToken(
                    placed, DragLookupController.flowPosition(line, Math.round(x), Math.round(y)),
                )
                assertEquals("line $i, box ${box.surface}", box.tokenIndex, match?.tokenIndex)
            }
        }
    }

    @Test fun `a tap inside a box lands on it`() {
        val boxes = TapLookupGeometry.wordBoxes(horizontal("hello world"), 0, listOf("hello", "world"), pad, gap)
        assertEquals(0, TapLookupGeometry.hitTest(boxes, 120f, 60f, slopPx = 6f))
        assertEquals(1, TapLookupGeometry.hitTest(boxes, 190f, 60f, slopPx = 6f))
    }

    @Test fun `a tap just outside a box lands on it within the slop and on nothing beyond`() {
        val boxes = TapLookupGeometry.wordBoxes(horizontal("hello world"), 0, listOf("hello", "world"), pad, gap)
        // The boxes end at y = 73.
        assertEquals(0, TapLookupGeometry.hitTest(boxes, 120f, 78f, slopPx = 6f))
        assertNull(TapLookupGeometry.hitTest(boxes, 120f, 80f, slopPx = 6f))
        assertNull("far from every word", TapLookupGeometry.hitTest(boxes, 400f, 400f, slopPx = 6f))
    }

    @Test fun `a tap inside one box and within the slop of a nearer-centred one lands on the box it is in`() {
        // A long word, then a short one right after it.
        val line = horizontal("abcdefgh i")
        val boxes = TapLookupGeometry.wordBoxes(line, 0, listOf("abcdefgh", "i"), pad, gap)
        // x = 181 is inside "abcdefgh" (97..183) and 4 px from "i" (187..203).
        assertEquals(0, TapLookupGeometry.hitTest(boxes, 181f, 60f, slopPx = 6f))
        // Between them, the nearer edge wins.
        assertEquals(1, TapLookupGeometry.hitTest(boxes, 186f, 60f, slopPx = 6f))
    }

    // ── the buffer: a tap that misses every box by a little picks the
    //    closest word, and overlapping reaches resolve by distance. ──────

    @Test fun `a tap in the gap between two lines picks the nearer line's word`() {
        val upper = horizontal("one", top = 100, bottom = 120)
        val lower = horizontal("two", top = 160, bottom = 180)
        val boxes = TapLookupGeometry.wordBoxes(upper, 0, listOf("one"), pad, gap) +
            TapLookupGeometry.wordBoxes(lower, 1, listOf("two"), pad, gap)
        // The boxes span 97..123 and 157..183: y = 130 is 7 below the upper
        // and 27 above the lower; y = 150 the other way round.
        assertEquals(0, TapLookupGeometry.hitTest(boxes, 110f, 130f, slopPx = 24f))
        assertEquals(1, TapLookupGeometry.hitTest(boxes, 110f, 150f, slopPx = 24f))
        assertNull("beyond the buffer of both", TapLookupGeometry.hitTest(boxes, 110f, 230f, slopPx = 24f))
    }

    @Test fun `a tap inside two boxes that overlap goes to the one whose centre is nearer`() {
        val a = TapLookupGeometry.WordBox(0, 0, 0, "a", RectF(100f, 100f, 200f, 140f))
        val b = TapLookupGeometry.WordBox(1, 0, 0, "b", RectF(180f, 110f, 280f, 150f))
        // (185, 125) is inside both: about 35 from a's centre (150, 120) and
        // 45 from b's (230, 130).
        assertEquals(0, TapLookupGeometry.hitTest(listOf(a, b), 185f, 125f, slopPx = 24f))
        assertEquals("the order of the boxes does not decide", 1, TapLookupGeometry.hitTest(listOf(b, a), 185f, 125f, slopPx = 24f))
    }

    @Test fun `a box a tap is in beats a neighbour whose buffer reaches it`() {
        val small = TapLookupGeometry.WordBox(0, 0, 0, "s", RectF(100f, 100f, 110f, 110f))
        val large = TapLookupGeometry.WordBox(1, 0, 0, "l", RectF(112f, 60f, 400f, 150f))
        // (108, 105) is inside the small box and 4 from the large one, whose
        // buffer reaches it.
        assertEquals(0, TapLookupGeometry.hitTest(listOf(small, large), 108f, 105f, slopPx = 24f))
        // (111, 105) is 1 from the small box and 1 from the large one: the
        // nearer centre (the small box's) takes it.
        assertEquals(0, TapLookupGeometry.hitTest(listOf(small, large), 111f, 105f, slopPx = 24f))
    }

    // ── the controller cursor's step along a row ───────────────────────────

    private val right = SheetNavGeometry.Dir.RIGHT
    private val left = SheetNavGeometry.Dir.LEFT

    @Test fun `along a row the cursor passes a nearer word on the next row for the next word on its own`() {
        val bounds = listOf(
            RectF(97f, 297f, 143f, 333f),   // aa
            RectF(597f, 297f, 643f, 333f),  // bb, far along the same row
            RectF(157f, 337f, 203f, 373f),  // cc, just below aa
        )
        assertEquals(1, TapLookupGeometry.nextInRow(bounds, 0, right))
        assertEquals(0, TapLookupGeometry.nextInRow(bounds, 1, left))
        assertNull("the row ends", TapLookupGeometry.nextInRow(bounds, 1, right))
        assertNull("nothing left of the first word on its row", TapLookupGeometry.nextInRow(bounds, 0, left))
    }

    @Test fun `the next line's padded box grazing this row is not in it, a word beside it in another column is`() {
        val bounds = listOf(
            RectF(100f, 100f, 150f, 140f),  // this word
            RectF(160f, 132f, 200f, 172f),  // the next line, overlapping by 8 of 40
            RectF(400f, 104f, 450f, 144f),  // another column, 4 lower, overlapping by 36
        )
        assertEquals(2, TapLookupGeometry.nextInRow(bounds, 0, right))
    }

    @Test fun `on a vertical column the cursor steps down and up along it`() {
        val bounds = listOf(
            RectF(200f, 100f, 230f, 140f),  // the column's first word
            RectF(200f, 145f, 230f, 185f),  // its second
            RectF(160f, 110f, 190f, 150f),  // the next column, to the left
        )
        assertEquals(1, TapLookupGeometry.nextInRow(bounds, 0, SheetNavGeometry.Dir.DOWN))
        assertEquals(0, TapLookupGeometry.nextInRow(bounds, 1, SheetNavGeometry.Dir.UP))
        assertNull(TapLookupGeometry.nextInRow(bounds, 1, SheetNavGeometry.Dir.DOWN))
    }
}
