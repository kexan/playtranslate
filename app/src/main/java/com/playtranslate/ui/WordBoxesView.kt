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
import com.playtranslate.R
import com.playtranslate.themeColor
import kotlin.math.ceil
import kotlin.math.min

/**
 * The word boxes of a capture's Definitions presentation: every word
 * underlined in the accent (a rounded stroke near its box's bottom edge, or
 * its right edge on an upright vertical column), while the boxes themselves
 * stay invisible hit targets; the game dimmed around the highlighted box
 * with a hole its shape (the spotlight), and an accent glow along that
 * word's underline over the scrim, a tight bright core and a wider haze; no
 * fill. While a word's card is up the other words' underlines are hidden
 * ([setOutlined]). [WordLookupSession] decides what is in the boxes, which
 * is highlighted and which are outlined. Three plain children,
 * hosted by the capture layer;
 * coordinates are the host's, which sits at the display origin. The scrim
 * ([spotlight]) is the lowest child; a host with a panel of its own moves it
 * into a parent beneath that panel ([CaptureOverlayLayer.scrimHolder]), and
 * it draws from this view's state wherever it lives.
 */
internal class WordBoxesView(context: Context) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val accent = context.themeColor(R.attr.ptAccent)
    private val boxRadius = dp(BOX_RADIUS_DP)

    private var boxes: List<TapLookupGeometry.WordBox> = emptyList()

    /** Per-box underline colors by index; boxes without one use [accent]. */
    private var highlights: Map<Int, Int> = emptyMap()

    /** The box the spotlight leaves undimmed and the glow is around, or
     *  none (no dimming, no glow). */
    private var highlighted: Int? = null

    /** The boxes whose underlines are drawn, by index; null draws every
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
     * The accent glow along the highlighted word's underline, over the scrim,
     * with the text region clipped out (the glyphs stay clear). A view of
     * its own, the box plus [GLOW_REACH_DP] on every side, turned with a
     * slanted box, on a software layer, so the blur does not rest on the
     * hardware renderer's support for mask filters.
     */
    private val glow = object : View(context) {
        private val reach = dp(GLOW_REACH_DP)
        private val core = glowPaint(GLOW_CORE_ALPHA, GLOW_CORE_BLUR_DP, GLOW_CORE_SPREAD_DP)
        private val haze = glowPaint(GLOW_HAZE_ALPHA, GLOW_HAZE_BLUR_DP, GLOW_HAZE_SPREAD_DP)
        /** The box in this view's frame, [reach] in from every side. */
        private val box = RectF()
        private var vertical = false
        private val text = Path()

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            visibility = GONE
        }

        private fun glowPaint(alpha: Int, blurDp: Float, spreadDp: Float) =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = dp(UNDERLINE_STROKE_DP) + 2 * dp(spreadDp)
                color = Color.argb(alpha, Color.red(accent), Color.green(accent), Color.blue(accent))
                maskFilter = BlurMaskFilter(dp(blurDp), BlurMaskFilter.Blur.NORMAL)
            }

        /** Along [b]'s underline, or hidden for null. */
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
            // Clip out the text region inside the box (everything but the
            // underline band), so the glow never washes over the glyphs.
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
            drawGlow(canvas, haze)
            drawGlow(canvas, core)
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

    /** The words' underlines, over the spotlight and its glow. */
    private val boxesView = object : View(context) {
        private val stroke = strokePaint(accent, dp(UNDERLINE_STROKE_DP))
        private val highlightStrokes = HashMap<Int, Paint>()

        override fun onDraw(canvas: Canvas) {
            val only = outlined
            for (i in boxes.indices) {
                if (only != null && i !in only) continue
                val color = highlights[i]
                val paint = if (color == null) stroke else highlightStrokes.getOrPut(color) {
                    strokePaint(color, stroke.strokeWidth)
                }
                drawWordUnderline(
                    canvas, boxes[i], paint,
                    dp(UNDERLINE_OFFSET_DP), dp(UNDERLINE_END_INSET_DP),
                )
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

    /** The boxes whose underlines are drawn now. */
    val outlinedBoxes: List<TapLookupGeometry.WordBox>
        get() = outlined?.let { only -> boxes.filterIndexed { i, _ -> i in only } } ?: boxes

    /** Show [list]. */
    fun setBoxes(list: List<TapLookupGeometry.WordBox>) {
        boxes = list
        highlights = emptyMap()
        boxesView.invalidate()
        showHighlight()
    }

    /** Underline the word at each index with [colors]'s color; boxes without
     *  one use the default accent. Null clears every box's highlight. */
    fun setHighlights(colors: Map<Int, Int>?) {
        val next = colors.orEmpty()
        if (highlights == next) return
        highlights = next
        boxesView.invalidate()
    }

    /** Draw the underlines of the boxes at [only] alone, the others' hidden
     *  (they stay where they are, and a tap still finds them); every box's
     *  for null. */
    fun setOutlined(only: Set<Int>?) {
        if (outlined == only) return
        outlined = only
        boxesView.invalidate()
    }

    /** Dim the game around the box at [index] and set the glow along its
     *  underline, or neither for none. */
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
        const val BOX_RADIUS_DP = 4f

        /** The paint every word's underline is stroked with, [widthPx] wide
         *  in the canvas's own units. */
        fun strokePaint(accent: Int, widthPx: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = widthPx
            color = accent
        }

        /** One word's underline: the one drawing of a word of Definitions.
         *  This view draws its words with it, and so does the camera's live
         *  preview, which rasterizes each word's underline and warps it with
         *  the tracked frame
         *  ([com.playtranslate.camera.render.rasterizeWordUnderlines]), so a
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
