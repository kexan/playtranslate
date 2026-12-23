package com.playtranslate.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.materialswitch.MaterialSwitch
import com.playtranslate.R
import com.playtranslate.WordMarkerStyle
import com.playtranslate.themeColor
import kotlinx.coroutines.launch

/**
 * Appearance sub-page: theme-mode (System/Dark/Light) + accent-color pickers,
 * plus global word-highlighting options (game-screen/source-text switches and
 * the Definitions Boxes/Underline marker style).
 *
 * Renders from [AppearanceViewModel.state] (Prefs is the source of truth). A
 * theme/accent selection writes the pref via the VM and `recreate()`s this
 * Activity so `applyTheme` re-resolves the palette + accent for a live preview
 * — the same recreate-per-change behavior the old inline pickers drove on
 * MainActivity. MainActivity, sitting behind this page, re-applies on its next
 * onResume by diffing the theme/accent prefs. The word-highlighting controls
 * do not affect the palette, so they write prefs and update in place without
 * recreating the Activity.
 */
class AppearanceSettingsActivity : SettingsSubPageActivity() {

    override val layoutResId = R.layout.activity_appearance_settings

    private val vm: AppearanceViewModel by viewModels()

    private lateinit var highlightGameRow: View
    private lateinit var highlightSourceRow: View
    private lateinit var highlightGameSwitch: MaterialSwitch
    private lateinit var highlightSourceSwitch: MaterialSwitch
    private val markerStyleTiles = linkedMapOf<WordMarkerStyle, View>()
    private var updatingHighlightSwitches = false

    override fun onContentCreated(savedInstanceState: Bundle?) {
        val themeContainer = findViewById<LinearLayout>(R.id.llThemeModePicker)
        val accentContainer = findViewById<WrappingLinearLayout>(R.id.llAccentPicker)
        val markerContainer = findViewById<LinearLayout>(R.id.llMarkerStylePicker)
        findViewById<View>(R.id.headerWordHighlighting)
            .findViewById<TextView>(R.id.tvGroupTitle).text =
            getString(R.string.appearance_highlighting_header)
        configureHighlightRows()
        val initial = vm.state.value
        buildMarkerStylePicker(markerContainer, initial.wordMarkerStyle)

        var lastThemeMode: ThemeMode? = null
        var lastAccent: AccentColor? = null
        var lastMarkerStyle: WordMarkerStyle = initial.wordMarkerStyle
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.state.collect { state ->
                    if (state.themeMode != lastThemeMode) {
                        buildThemeModePicker(themeContainer, state.themeMode)
                        lastThemeMode = state.themeMode
                    }
                    if (state.accent != lastAccent) {
                        buildAccentPicker(accentContainer, state.accent)
                        lastAccent = state.accent
                    }
                    renderHighlightSwitches(state)
                    if (state.wordMarkerStyle != lastMarkerStyle) {
                        updateMarkerStyleSelection(state.wordMarkerStyle)
                        lastMarkerStyle = state.wordMarkerStyle
                    }
                }
            }
        }
    }

    private fun configureHighlightRows() {
        val initial = vm.state.value

        highlightGameRow = findViewById(R.id.rowHighlightGameScreen)
        highlightGameSwitch = highlightGameRow.findViewById(R.id.switchRowToggle)
        configureHighlightRow(
            row = highlightGameRow,
            switch = highlightGameSwitch,
            titleRes = R.string.appearance_highlight_game_screen,
            summaryRes = R.string.appearance_highlight_game_screen_summary,
            initialChecked = initial.jitenHighlightOverlay,
            onChanged = { vm.setJitenHighlightOverlay(it) },
        )

        highlightSourceRow = findViewById(R.id.rowHighlightSourceText)
        highlightSourceSwitch = highlightSourceRow.findViewById(R.id.switchRowToggle)
        configureHighlightRow(
            row = highlightSourceRow,
            switch = highlightSourceSwitch,
            titleRes = R.string.appearance_highlight_source_text,
            summaryRes = R.string.appearance_highlight_source_text_summary,
            initialChecked = initial.jitenHighlightSource,
            onChanged = { vm.setJitenHighlightSource(it) },
        )
    }

    /**
     * The whole row is the one accessible control for this setting: it carries
     * the label, click action and checkable/checked state, while the visual
     * child switch is hidden from accessibility so TalkBack doesn't announce a
     * second, duplicate toggle. D-pad focus and tap still target the row.
     */
    private fun configureHighlightRow(
        row: View,
        switch: MaterialSwitch,
        @StringRes titleRes: Int,
        @StringRes summaryRes: Int,
        initialChecked: Boolean,
        onChanged: (Boolean) -> Unit,
    ) {
        val title = getString(titleRes)
        row.findViewById<TextView>(R.id.tvRowTitle).text = title
        row.findViewById<TextView>(R.id.tvRowSubtitle).apply {
            text = getString(summaryRes)
            visibility = View.VISIBLE
        }
        switch.isChecked = initialChecked
        switch.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        row.accessibilityDelegate = CheckableSwitchRowDelegate(switch, title)
        switch.setOnCheckedChangeListener { _, checked ->
            if (!updatingHighlightSwitches) {
                onChanged(checked)
                notifyRowAccessibilityChanged(row)
            }
        }
        row.setOnClickListener { switch.toggle() }
    }

    private fun renderHighlightSwitches(state: AppearanceUiState) {
        val gameChanged = highlightGameSwitch.isChecked != state.jitenHighlightOverlay
        val sourceChanged = highlightSourceSwitch.isChecked != state.jitenHighlightSource
        updatingHighlightSwitches = true
        highlightGameSwitch.isChecked = state.jitenHighlightOverlay
        highlightSourceSwitch.isChecked = state.jitenHighlightSource
        updatingHighlightSwitches = false
        if (gameChanged) notifyRowAccessibilityChanged(highlightGameRow)
        if (sourceChanged) notifyRowAccessibilityChanged(highlightSourceRow)
    }

    private fun notifyRowAccessibilityChanged(row: View) {
        row.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    /** Presents a row + child switch as one labeled checkable control. */
    private class CheckableSwitchRowDelegate(
        private val switch: MaterialSwitch,
        private val label: CharSequence,
    ) : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.isCheckable = true
            info.isChecked = switch.isChecked
            info.isEnabled = host.isEnabled && switch.isEnabled
            info.isClickable = host.isClickable
            info.contentDescription = label
            if (host.isClickable) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            }
        }

        @Suppress("DEPRECATION")
        override fun onPopulateAccessibilityEvent(host: View, event: AccessibilityEvent) {
            super.onPopulateAccessibilityEvent(host, event)
            event.isChecked = switch.isChecked
            event.contentDescription = label
        }
    }

    private fun onThemeModeSelected(mode: ThemeMode) {
        if (vm.state.value.themeMode == mode) return
        vm.setThemeMode(mode)
        recreate()
    }

    private fun onAccentSelected(accent: AccentColor) {
        if (vm.state.value.accent == accent) return
        vm.setAccent(accent)
        recreate()
    }

    private fun onWordMarkerStyleSelected(style: WordMarkerStyle) {
        vm.setWordMarkerStyle(style)
        // Update the selected border immediately for D-pad/tap feedback; the
        // observed state confirms the same value once Prefs broadcasts it.
        updateMarkerStyleSelection(style)
    }

    private fun buildMarkerStylePicker(
        container: LinearLayout,
        current: WordMarkerStyle,
    ) {
        markerStyleTiles.clear()
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val tileRadius = 12 * dp
        val markerColor = themeColor(R.attr.ptTextMuted)

        data class StyleOption(val style: WordMarkerStyle, val labelRes: Int)
        val options = listOf(
            StyleOption(WordMarkerStyle.BOXES, R.string.appearance_marker_boxes),
            StyleOption(WordMarkerStyle.UNDERLINE, R.string.appearance_marker_underline),
        )

        options.forEachIndexed { idx, opt ->
            val tile = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).also { lp ->
                    if (idx > 0) lp.marginStart = (10 * dp).toInt()
                }
                background = GradientDrawable().apply {
                    cornerRadius = tileRadius
                    setColor(Color.TRANSPARENT)
                    setStroke(
                        (2 * dp).toInt().coerceAtLeast(1),
                        themeColor(R.attr.ptOutline),
                    )
                }
                setPadding((4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
                isClickable = true
                isFocusable = true
                contentDescription = getString(opt.labelRes)
                foreground = TypedValue().let { tv ->
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    ContextCompat.getDrawable(this@AppearanceSettingsActivity, tv.resourceId)
                }
                setOnClickListener { onWordMarkerStyleSelected(opt.style) }
            }

            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                )
            }

            // Small preview of the marker shape: two boxed or underlined word
            // glyphs, so the choice reads without relying on the label alone.
            val preview = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (32 * dp).toInt(),
                )
            }
            val previewRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                )
            }
            repeat(2) { i ->
                val marker = View(this).apply {
                    if (opt.style == WordMarkerStyle.BOXES) {
                        layoutParams = LinearLayout.LayoutParams(
                            (20 * dp).toInt(), (14 * dp).toInt()
                        ).also { lp -> if (i > 0) lp.marginStart = (6 * dp).toInt() }
                        background = GradientDrawable().apply {
                            cornerRadius = 3 * dp
                            setColor(Color.TRANSPARENT)
                            setStroke((1.5f * dp).toInt().coerceAtLeast(1), markerColor)
                        }
                    } else {
                        layoutParams = LinearLayout.LayoutParams(
                            (20 * dp).toInt(), (2 * dp).toInt().coerceAtLeast(1)
                        ).also { lp ->
                            if (i > 0) lp.marginStart = (6 * dp).toInt()
                            lp.gravity = Gravity.CENTER_VERTICAL
                        }
                        background = GradientDrawable().apply {
                            cornerRadius = dp
                            setColor(markerColor)
                        }
                    }
                }
                previewRow.addView(marker)
            }
            preview.addView(previewRow)
            inner.addView(preview)

            val label = TextView(this).apply {
                text = getString(opt.labelRes)
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setTextColor(themeColor(R.attr.ptText))
                setPadding(0, (6 * dp).toInt(), 0, (2 * dp).toInt())
            }
            inner.addView(label)
            tile.addView(inner)
            markerStyleTiles[opt.style] = tile
            container.addView(tile)
        }
        updateMarkerStyleSelection(current)
    }

    private fun updateMarkerStyleSelection(current: WordMarkerStyle) {
        val dp = resources.displayMetrics.density
        val stroke = (2 * dp).toInt().coerceAtLeast(1)
        val accentColor = themeColor(R.attr.ptAccent)
        val outlineColor = themeColor(R.attr.ptOutline)
        markerStyleTiles.forEach { (style, tile) ->
            val selected = style == current
            tile.isSelected = selected
            (tile.background as? GradientDrawable)?.setStroke(
                stroke,
                if (selected) accentColor else outlineColor,
            )
        }
    }

    private fun buildThemeModePicker(container: LinearLayout, current: ThemeMode) {
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val tileRadius = 12 * dp
        val swatchRadius = 8 * dp
        val accentColor = themeColor(R.attr.ptAccent)
        val outlineColor = themeColor(R.attr.ptOutline)

        val darkBg = ContextCompat.getColor(this, R.color.pt_dark_bg)
        val darkText = ContextCompat.getColor(this, R.color.pt_dark_text)
        val lightBg = ContextCompat.getColor(this, R.color.pt_light_bg)
        val lightText = ContextCompat.getColor(this, R.color.pt_light_text)

        data class ModeOption(val mode: ThemeMode, val label: String)
        val modes = listOf(
            ModeOption(ThemeMode.SYSTEM, getString(R.string.pt_theme_mode_system)),
            ModeOption(ThemeMode.DARK, getString(R.string.pt_theme_mode_dark)),
            ModeOption(ThemeMode.LIGHT, getString(R.string.pt_theme_mode_light)),
        )

        modes.forEachIndexed { idx, opt ->
            val selected = opt.mode == current
            val tile = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).also { lp ->
                    if (idx > 0) lp.marginStart = (10 * dp).toInt()
                }
                background = GradientDrawable().apply {
                    cornerRadius = tileRadius
                    setColor(Color.TRANSPARENT)
                    setStroke((2 * dp).toInt(), if (selected) accentColor else outlineColor)
                }
                setPadding((4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
                isClickable = true
                isFocusable = true
                foreground = TypedValue().let { tv ->
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    ContextCompat.getDrawable(this@AppearanceSettingsActivity, tv.resourceId)
                }
                setOnClickListener { onThemeModeSelected(opt.mode) }
            }

            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val swatchH = (52 * dp).toInt()
            val swatch = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, swatchH
                )
                background = when (opt.mode) {
                    ThemeMode.DARK -> GradientDrawable().apply {
                        setColor(darkBg); cornerRadius = swatchRadius
                    }
                    ThemeMode.LIGHT -> GradientDrawable().apply {
                        setColor(lightBg); cornerRadius = swatchRadius
                    }
                    ThemeMode.SYSTEM -> DiagonalSplitDrawable(
                        topLeftColor = darkBg,
                        bottomRightColor = lightBg,
                        cornerRadius = swatchRadius,
                    )
                }
                setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
            }

            // Faux text bars for solid Light/Dark previews. System tile is
            // intentionally bare so the diagonal split reads cleanly.
            if (opt.mode != ThemeMode.SYSTEM) {
                val barColor = if (opt.mode == ThemeMode.DARK) darkText else lightText
                swatch.post {
                    swatch.removeAllViews()
                    val availW = swatch.width - swatch.paddingLeft - swatch.paddingRight
                    if (availW <= 0) return@post

                    fun makeBar(widthFraction: Float, height: Int, alphaFrac: Float): View {
                        return View(this).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                (availW * widthFraction).toInt(), (height * dp).toInt()
                            )
                            background = GradientDrawable().apply {
                                setColor(barColor)
                                cornerRadius = 2 * dp
                                this.alpha = (alphaFrac * 255).toInt()
                            }
                        }
                    }
                    swatch.addView(makeBar(0.40f, 4, 0.8f))
                    swatch.addView(makeBar(0.70f, 3, 0.4f).also {
                        (it.layoutParams as LinearLayout.LayoutParams).topMargin = (4 * dp).toInt()
                    })
                    swatch.addView(makeBar(0.55f, 3, 0.4f).also {
                        (it.layoutParams as LinearLayout.LayoutParams).topMargin = (4 * dp).toInt()
                    })
                }
            }

            inner.addView(swatch)

            val label = TextView(this).apply {
                text = opt.label
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                setTextColor(themeColor(R.attr.ptText))
                setPadding(0, (6 * dp).toInt(), 0, (2 * dp).toInt())
            }
            inner.addView(label)

            tile.addView(inner)
            container.addView(tile)
        }
    }

    private fun buildAccentPicker(container: WrappingLinearLayout, current: AccentColor) {
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val swatchSize = (48 * dp).toInt()
        val ringStroke = (2 * dp).toInt()
        val innerInset = (8 * dp).toInt()
        container.horizontalSpacingPx = (8 * dp).toInt()
        container.verticalSpacingPx = (12 * dp).toInt()

        AccentColor.values().forEach { accent ->
            val color = ContextCompat.getColor(this, accent.color)
            val selected = accent == current

            val ringDrawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                if (selected) setStroke(ringStroke, color)
            }
            val innerDrawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            val layered = LayerDrawable(arrayOf(ringDrawable, innerDrawable)).apply {
                setLayerInset(1, innerInset, innerInset, innerInset, innerInset)
            }

            val swatch = FrameLayout(this).apply {
                layoutParams = ViewGroup.LayoutParams(swatchSize, swatchSize)
                background = layered
                isClickable = true
                isFocusable = true
                contentDescription = getString(accent.displayName)
                foreground = TypedValue().let { tv ->
                    theme.resolveAttribute(
                        android.R.attr.selectableItemBackgroundBorderless, tv, true
                    )
                    ContextCompat.getDrawable(this@AppearanceSettingsActivity, tv.resourceId)
                }
                setOnClickListener { onAccentSelected(accent) }
            }
            container.addView(swatch)
        }
    }
}
