package com.playtranslate.ui

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.VisibleForTesting
import com.playtranslate.R
import com.playtranslate.WordMarkerStyle
import com.playtranslate.themeColor
import kotlin.math.ceil
import kotlin.math.min

/**
 * The word markers of a capture's Definitions presentation: a rounded box
 * around or a rounded underline beneath every styled word in its highlight
 * color (the palette leaves unmarked words with no color, so they draw
 * nothing; when Jiten styling is unavailable or off, every word draws the
 * ordinary accent marker instead) while the boxes themselves stay invisible
 * hit targets; the game
 * dimmed around the highlighted box with a hole its shape (the spotlight),
 * and an accent glow outside that box (boxes style) or along that word's
 * underline (underline style) over the scrim; no fill. While a word's card is
 * up the other words' markers are hidden ([setOutlined]).
 * [WordLookupSession] decides what is in the boxes, which is highlighted and
 * which are outlined. Three plain children, hosted by the capture layer;
 * coordinates are the host's, which sits at the display origin. The scrim
 * ([spotlight]) is the lowest child; a host with a panel of its own moves it
 * into a parent beneath that panel ([CaptureOverlayLayer.scrimHolder]), and
 * it draws from this view's state wherever it lives.
 */
internal class WordBoxesView(
    context: Context,
    @VisibleForTesting val markerStyle: WordMarkerStyle = WordMarkerStyle.BOXES,
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val accent = context.themeColor(R.attr.ptAccent)
    private val boxRadius = dp(BOX_RADIUS_DP)

    private var boxes: List<TapLookupGeometry.WordBox> = emptyList()

    /** Per-box marker colors by index; with [paletteActive] true, boxes
     *  without one draw no marker. */
    private var highlights: Map<Int, Int> = emptyMap()

    /** True when Jiten's palette owns the markers (only styles with a color
     *  draw); false when Jiten styling is unavailable or off, so every box
     *  draws the ordinary accent marker. */
    private var paletteActive: Boolean = true

    /** The box the spotlight leaves undimmed and the glow is around, or
     *  none (no dimming, no glow). */
    private var highlighted: Int? = null

    /** The boxes whose markers are drawn, by index; null draws every
     *  box's. */
    private var outlined: Set<Int>? = null

    /** The spotlight: a dark scrim over the whole game with a hole the
     *  highlighted box's shape, so the word is the only part not dimmed,
     *  whatever the game's colours. Under everything else. */
    val spotlight: View = object : View(context) {
        private val scrim = Color.argb(SPOTLIGHT_SCRIM_ALPHA, 0, 0, 0)
        private val hole = Path()
        private val turn = Matrix()

        override fun onDraw(canvas: Canvas) {
            val lit = highlighted?.let { boxes.getOrNull(it) } ?: return
            hole.reset()
            hole.addRoundRect(lit.rect, boxRadius, boxRadius, Path.Direction.CW)
            if (lit.angleDeg != 0f) {
                turn.setRotate(lit.angleDeg, lit.pivotX, lit.pivotY)
                hole.transform(turn)
            }
            val save = canvas.save()
            canvas.clipOutPath(hole)
            canvas.drawColor(scrim)
            canvas.restoreToCount(save)
        }
    }

    /**
     * The accent glow around the highlighted box, over the scrim, outside
     * the box only (the word stays clear) for boxes markers, or along its
     * underline with the text region clipped out for underline markers. A
     * view of its own, the box plus [GLOW_REACH_DP] on every side, turned
     * with a slanted box, on a software layer, so the blur does not rest on
     * the hardware renderer's support for mask filters.
     */
    private val glow = object : View(context) {
        private val reach = dp(GLOW_REACH_DP)
        private val boxCore = boxGlowPaint(GLOW_CORE_ALPHA, GLOW_CORE_BLUR_DP)
        private val boxHaze = boxGlowPaint(GLOW_HAZE_ALPHA, GLOW_HAZE_BLUR_DP)
        private val underlineCore = underlineGlowPaint(
            GLOW_CORE_ALPHA, GLOW_CORE_BLUR_DP, GLOW_CORE_SPREAD_DP,
        )
        private val underlineHaze = underlineGlowPaint(
            GLOW_HAZE_ALPHA, GLOW_HAZE_BLUR_DP, GLOW_HAZE_SPREAD_DP,
        )
        /** The box in this view's frame, [reach] in from every side. */
        private val box = RectF()
        private val grown = RectF()
        private val hole = Path()
        private var vertical = false
        private val text = Path()

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            visibility = GONE
        }

        private fun boxGlowPaint(alpha: Int, blurDp: Float) =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(alpha, Color.red(accent), Color.green(accent), Color.blue(accent))
                maskFilter = BlurMaskFilter(dp(blurDp), BlurMaskFilter.Blur.NORMAL)
            }

        private fun underlineGlowPaint(alpha: Int, blurDp: Float, spreadDp: Float) =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = dp(UNDERLINE_STROKE_DP) + 2 * dp(spreadDp)
                color = Color.argb(alpha, Color.red(accent), Color.green(accent), Color.blue(accent))
                maskFilter = BlurMaskFilter(dp(blurDp), BlurMaskFilter.Blur.NORMAL)
            }

        /** Around [b], or hidden for null. */
        fun show(b: TapLookupGeometry.WordBox?) {
            if (b == null) {
                visibility = GONE
                return
            }
            val r = b.rect
            box.set(reach, reach, reach + r.width(), reach + r.height())
            vertical = b.vertical
            val lp = layoutParams as LayoutParams
            val w = ceil(r.width() + 2 * reach).toInt()
            val h = ceil(r.height() + 2 * reach).toInt()
            if (lp.width != w || lp.height != h) {
                lp.width = w
                lp.height = h
                layoutParams = lp
            }
            val originX = r.left - reach
            val originY = r.top - reach
            translationX = originX
            translationY = originY
            // The box's own turn about its line's pivot, as the boxes draw it.
            pivotX = b.pivotX - originX
            pivotY = b.pivotY - originY
            rotation = b.angleDeg
            visibility = VISIBLE
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (markerStyle == WordMarkerStyle.UNDERLINE) drawUnderlineGlow(canvas)
            else drawBoxGlow(canvas)
        }

        /** The box's glow blurred by [paint] outside the box only. */
        private fun drawBoxGlow(canvas: Canvas) {
            hole.reset()
            hole.addRoundRect(box, boxRadius, boxRadius, Path.Direction.CW)
            val save = canvas.save()
            canvas.clipOutPath(hole)
            drawGrown(canvas, dp(GLOW_HAZE_SPREAD_DP), boxHaze)
            drawGrown(canvas, dp(GLOW_CORE_SPREAD_DP), boxCore)
            canvas.restoreToCount(save)
        }

        /** The box grown by [spread] on every side, blurred by [paint]. */
        private fun drawGrown(canvas: Canvas, spread: Float, paint: Paint) {
            grown.set(box)
            grown.inset(-spread, -spread)
            canvas.drawRoundRect(grown, boxRadius + spread, boxRadius + spread, paint)
        }

        /** The underline's glow, clipping out the text region inside the box
         *  (everything but the underline band), so it never washes over the
         *  glyphs. */
        private fun drawUnderlineGlow(canvas: Canvas) {
            val band = dp(UNDERLINE_OFFSET_DP + UNDERLINE_STROKE_DP / 2f)
            text.reset()
            if (vertical) {
                val textRight = maxOf(box.left, box.right - band)
                if (textRight > box.left && box.bottom > box.top) {
                    text.addRect(box.left, box.top, textRight, box.bottom, Path.Direction.CW)
                }
            } else {
                val textBottom = maxOf(box.top, box.bottom - band)
                if (box.right > box.left && textBottom > box.top) {
                    text.addRect(box.left, box.top, box.right, textBottom, Path.Direction.CW)
                }
            }
            val save = canvas.save()
            canvas.clipOutPath(text)
            drawGlow(canvas, underlineHaze)
            drawGlow(canvas, underlineCore)
            canvas.restoreToCount(save)
        }

        /** The underline blurred by [paint], in the box's local frame. */
        private fun drawGlow(canvas: Canvas, paint: Paint) {
            drawUnderline(
                canvas, box, vertical, paint,
                dp(UNDERLINE_OFFSET_DP), dp(UNDERLINE_END_INSET_DP),
            )
        }
    }

    /** The words' markers, over the spotlight and its glow. */
    private val boxesView = object : View(context) {
        private val strokes = HashMap<Int, Paint>()

        override fun onDraw(canvas: Canvas) {
            val only = outlined
            if (!paletteActive) {
                for (i in boxes.indices) {
                    if (only != null && i !in only) continue
                    drawMarker(canvas, boxes[i], accent)
                }
                return
            }
            for ((i, color) in highlights) {
                val box = boxes.getOrNull(i) ?: continue
                if (only != null && i !in only) continue
                drawMarker(canvas, box, color)
            }
        }

        private fun drawMarker(canvas: Canvas, box: TapLookupGeometry.WordBox, color: Int) {
            if (markerStyle == WordMarkerStyle.UNDERLINE) {
                val paint = strokes.getOrPut(color) {
                    strokePaint(color, dp(UNDERLINE_STROKE_DP))
                }
                drawWordUnderline(
                    canvas, box, paint,
                    dp(UNDERLINE_OFFSET_DP), dp(UNDERLINE_END_INSET_DP),
                )
            } else {
                val paint = strokes.getOrPut(color) {
                    strokePaint(color, dp(BOX_STROKE_DP))
                }
                strokeBox(canvas, box, paint, boxRadius)
            }
        }
    }

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        addView(spotlight, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(glow, LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT))
        addView(boxesView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** The boxes shown now. */
    val shownBoxes: List<TapLookupGeometry.WordBox> get() = boxes

    /** The boxes whose markers are drawn now. */
    val outlinedBoxes: List<TapLookupGeometry.WordBox>
        get() = outlined?.let { only -> boxes.filterIndexed { i, _ -> i in only } } ?: boxes

    /** Show [list]. */
    fun setBoxes(list: List<TapLookupGeometry.WordBox>) {
        boxes = list
        highlights = emptyMap()
        boxesView.invalidate()
        showHighlight()
    }

    /** With [paletteActive] true, draw markers only for the boxes in
     *  [colors], each with its own color; boxes without one draw nothing.
     *  With [paletteActive] false (Jiten styling unavailable or off), draw
     *  the ordinary accent marker for every box, [colors] ignored. Null
     *  clears every box's highlight. */
    fun setHighlights(colors: Map<Int, Int>?, paletteActive: Boolean = true) {
        val next = colors.orEmpty()
        if (highlights == next && this.paletteActive == paletteActive) return
        highlights = next
        this.paletteActive = paletteActive
        boxesView.invalidate()
    }

    /** Draw the markers of the boxes at [only] alone, the others' hidden
     *  (they stay where they are, and a tap still finds them); every box's
     *  for null. */
    fun setOutlined(only: Set<Int>?) {
        if (outlined == only) return
        outlined = only
        boxesView.invalidate()
    }

    /** Dim the game around the box at [index] and set the glow around it,
     *  or neither for none. */
    fun setHighlight(index: Int?) {
        if (highlighted == index) return
        highlighted = index
        showHighlight()
    }

    private fun showHighlight() {
        spotlight.invalidate()
        glow.show(highlighted?.let { boxes.getOrNull(it) })
    }

    companion object {
        const val UNDERLINE_STROKE_DP = 2.5f
        const val UNDERLINE_OFFSET_DP = 2.5f
        const val UNDERLINE_END_INSET_DP = 1.5f
        const val BOX_STROKE_DP = 2f
        const val BOX_RADIUS_DP = 4f

        /** The paint every word's marker is stroked with, [widthPx] wide in
         *  the canvas's own units. */
        fun strokePaint(accent: Int, widthPx: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = widthPx
            color = accent
        }

        /** One word's box, stroked: the box drawing of a word of Definitions.
         *  This view draws its boxes with it, and so does the camera's live
         *  preview, which rasterizes each word's marker and warps it with
         *  the tracked frame
         *  ([com.playtranslate.camera.render.rasterizeWordMarkers]), so a
         *  word looks the same live and in a review. */
        fun strokeBox(canvas: Canvas, box: TapLookupGeometry.WordBox, stroke: Paint, radius: Float) {
            val save = canvas.save()
            if (box.angleDeg != 0f) canvas.rotate(box.angleDeg, box.pivotX, box.pivotY)
            canvas.drawRoundRect(box.rect, radius, radius, stroke)
            canvas.restoreToCount(save)
        }

        /** One word's underline: the underline drawing of a word of
         *  Definitions. This view draws its underlines with it, and so does
         *  the camera's live preview, which rasterizes each word's marker and
         *  warps it with the tracked frame
         *  ([com.playtranslate.camera.render.rasterizeWordMarkers]), so a
         *  word looks the same live and in a review. */
        fun drawWordUnderline(
            canvas: Canvas,
            box: TapLookupGeometry.WordBox,
            stroke: Paint,
            offsetPx: Float,
            endInsetPx: Float,
        ) {
            val save = canvas.save()
            if (box.angleDeg != 0f) canvas.rotate(box.angleDeg, box.pivotX, box.pivotY)
            drawUnderline(canvas, box.rect, box.vertical, stroke, offsetPx, endInsetPx)
            canvas.restoreToCount(save)
        }

        /** One underline in the box's own frame: horizontal near the bottom
         *  edge, or vertical near the right edge of an upright column; the
         *  end inset is capped at a quarter of the flow length so tiny
         *  tokens still draw. */
        private fun drawUnderline(
            canvas: Canvas,
            rect: RectF,
            vertical: Boolean,
            stroke: Paint,
            offsetPx: Float,
            endInsetPx: Float,
        ) {
            if (vertical) {
                val flow = rect.height().coerceAtLeast(0f)
                val inset = min(endInsetPx, flow * 0.25f)
                val x = rect.right - offsetPx
                canvas.drawLine(x, rect.top + inset, x, rect.bottom - inset, stroke)
            } else {
                val flow = rect.width().coerceAtLeast(0f)
                val inset = min(endInsetPx, flow * 0.25f)
                val y = rect.bottom - offsetPx
                canvas.drawLine(rect.left + inset, y, rect.right - inset, y, stroke)
            }
        }

        /** 40% black over the game, the word's box the hole in it. */
        const val SPOTLIGHT_SCRIM_ALPHA = 0x66
        const val GLOW_CORE_SPREAD_DP = 2f
        const val GLOW_CORE_BLUR_DP = 5f
        const val GLOW_CORE_ALPHA = 0xFF
        const val GLOW_HAZE_SPREAD_DP = 4f
        const val GLOW_HAZE_BLUR_DP = 14f
        const val GLOW_HAZE_ALPHA = 0x99
        /** The glow view's margin past the box on every side. */
        const val GLOW_REACH_DP = 30f
    }
}
