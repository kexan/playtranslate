package com.playtranslate.ui

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.materialswitch.MaterialSwitch
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.TestSecretCodec
import com.playtranslate.WordMarkerStyle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

/**
 * The Appearance page's global "Word highlighting" card: the two switches and
 * the Boxes/Underline marker tile selector write prefs immediately, render the
 * stored values on (re)open, and leave the existing theme/accent pickers alone.
 */
@RunWith(RobolectricTestRunner::class)
class AppearanceSettingsActivityTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val controllers = mutableListOf<ActivityController<AppearanceSettingsActivity>>()

    @Before fun setUp() {
        // androidx keeps one AndroidViewModelFactory per process, holding the
        // Application it was first asked for; Robolectric makes a new
        // Application per test. Same reset as the other settings-page tests.
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("_instance")
            .apply { isAccessible = true }.set(null, null)
        clearPrefs()
    }

    @After fun tearDown() {
        controllers.forEach { it.pause().stop().destroy() }
        controllers.clear()
        clearPrefs()
    }

    private fun clearPrefs() {
        ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(): AppearanceSettingsActivity {
        val controller = Robolectric.buildActivity(AppearanceSettingsActivity::class.java).setup()
        controllers += controller
        idle()
        return controller.get()
    }

    private fun allViews(root: View): List<View> =
        if (root is ViewGroup) {
            listOf(root) + (0 until root.childCount).flatMap { allViews(root.getChildAt(it)) }
        } else {
            listOf(root)
        }

    private fun clickableForLabel(page: AppearanceSettingsActivity, label: String): View {
        val title = allViews(page.window.decorView).filterIsInstance<TextView>()
            .single { it.text.toString() == label }
        var current: View? = title
        while (current != null && !current.isClickable) current = current.parent as? View
        return requireNotNull(current) { "no clickable row for $label" }
    }

    @Test fun `highlight card shows global wording and defaults`() {
        val page = open()
        val texts = allViews(page.window.decorView).filterIsInstance<TextView>()
            .map { it.text.toString() }
        assertTrue(texts.contains(ctx.getString(R.string.appearance_highlighting_header)))
        assertTrue(texts.contains(ctx.getString(R.string.appearance_highlighting_summary)))
        assertTrue(texts.contains(ctx.getString(R.string.appearance_highlight_game_screen)))
        assertTrue(texts.contains(ctx.getString(R.string.appearance_highlight_source_text)))
        assertTrue(texts.contains(ctx.getString(R.string.appearance_marker_style)))

        val gameSwitch = page.findViewById<View>(R.id.rowHighlightGameScreen)
            .findViewById<MaterialSwitch>(R.id.switchRowToggle)
        val sourceSwitch = page.findViewById<View>(R.id.rowHighlightSourceText)
            .findViewById<MaterialSwitch>(R.id.switchRowToggle)
        assertTrue(gameSwitch.isChecked)
        assertTrue(sourceSwitch.isChecked)

        val boxes = clickableForLabel(page, ctx.getString(R.string.appearance_marker_boxes))
        val underline = clickableForLabel(page, ctx.getString(R.string.appearance_marker_underline))
        assertTrue("Boxes is the default style", boxes.isSelected)
        assertFalse(underline.isSelected)
    }

    @Test fun `highlight switches persist immediately and render stored values on reopen`() {
        val page = open()
        val gameRow = page.findViewById<View>(R.id.rowHighlightGameScreen)
        val sourceRow = page.findViewById<View>(R.id.rowHighlightSourceText)
        val gameSwitch = gameRow.findViewById<MaterialSwitch>(R.id.switchRowToggle)
        val sourceSwitch = sourceRow.findViewById<MaterialSwitch>(R.id.switchRowToggle)

        gameRow.performClick()
        idle()
        assertFalse(gameSwitch.isChecked)
        assertFalse(Prefs(ctx, TestSecretCodec()).jitenHighlightOverlay)
        assertTrue("source switch untouched", Prefs(ctx, TestSecretCodec()).jitenHighlightSource)
        assertTrue("word status chips untouched", Prefs(ctx, TestSecretCodec()).jitenShowStatus)
        assertFalse(
            "persisted under jiten_highlight_overlay",
            ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)
                .getBoolean("jiten_highlight_overlay", true),
        )

        sourceRow.performClick()
        idle()
        assertFalse(sourceSwitch.isChecked)
        assertFalse(Prefs(ctx, TestSecretCodec()).jitenHighlightSource)

        // Turn game highlight back on and reopen the page: both stored values
        // render, so off is not just a local view state.
        gameRow.performClick()
        idle()
        assertTrue(Prefs(ctx, TestSecretCodec()).jitenHighlightOverlay)
        assertFalse(Prefs(ctx, TestSecretCodec()).jitenHighlightSource)

        controllers.removeAt(controllers.lastIndex).pause().stop().destroy()
        val reopened = open()
        assertTrue(
            reopened.findViewById<View>(R.id.rowHighlightGameScreen)
                .findViewById<MaterialSwitch>(R.id.switchRowToggle).isChecked,
        )
        assertFalse(
            reopened.findViewById<View>(R.id.rowHighlightSourceText)
                .findViewById<MaterialSwitch>(R.id.switchRowToggle).isChecked,
        )
    }

    @Test fun `marker style tiles write pref and update selection without recreate`() {
        val page = open()
        val boxes = clickableForLabel(page, ctx.getString(R.string.appearance_marker_boxes))
        val underline = clickableForLabel(page, ctx.getString(R.string.appearance_marker_underline))
        assertTrue(boxes.isSelected)
        assertFalse(underline.isSelected)

        underline.performClick()
        idle()
        assertEquals(WordMarkerStyle.UNDERLINE, Prefs(ctx, TestSecretCodec()).wordMarkerStyle)
        assertTrue(underline.isSelected)
        assertFalse(boxes.isSelected)
        assertEquals(
            "UNDERLINE",
            ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)
                .getString("word_marker_style", null),
        )

        boxes.performClick()
        idle()
        assertEquals(WordMarkerStyle.BOXES, Prefs(ctx, TestSecretCodec()).wordMarkerStyle)
        assertTrue(boxes.isSelected)
        assertFalse(underline.isSelected)

        Prefs(ctx, TestSecretCodec()).wordMarkerStyle = WordMarkerStyle.UNDERLINE
        controllers.removeAt(controllers.lastIndex).pause().stop().destroy()
        val reopened = open()
        assertTrue(clickableForLabel(reopened, ctx.getString(R.string.appearance_marker_underline)).isSelected)
        assertFalse(clickableForLabel(reopened, ctx.getString(R.string.appearance_marker_boxes)).isSelected)
    }

    @Test fun `highlight switch rows expose one labeled checkable control to accessibility`() {
        val page = open()
        data class RowSpec(val rowId: Int, val title: String)
        val rows = listOf(
            RowSpec(R.id.rowHighlightGameScreen, ctx.getString(R.string.appearance_highlight_game_screen)),
            RowSpec(R.id.rowHighlightSourceText, ctx.getString(R.string.appearance_highlight_source_text)),
        )

        for (spec in rows) {
            val row = page.findViewById<View>(spec.rowId)
            val switch = row.findViewById<MaterialSwitch>(R.id.switchRowToggle)
            assertEquals(
                "the visual switch is hidden so the row is the single control",
                View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                switch.importantForAccessibility,
            )
            val node = row.createAccessibilityNodeInfo()
            assertEquals(spec.title, node.contentDescription.toString())
            assertTrue(node.isCheckable)
            assertTrue(node.isChecked)
            assertTrue(node.isClickable)
            assertTrue(node.isEnabled)
            assertTrue(
                "row exposes a click action",
                node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK) ||
                    (node.actions and AccessibilityNodeInfo.ACTION_CLICK) != 0,
            )
        }

        // Toggling via the row updates the node's checked state and enabled
        // state follows the row/switch.
        val gameRow = page.findViewById<View>(R.id.rowHighlightGameScreen)
        val gameSwitch = gameRow.findViewById<MaterialSwitch>(R.id.switchRowToggle)
        gameRow.performClick()
        idle()
        assertFalse(gameSwitch.isChecked)
        val gameNode = gameRow.createAccessibilityNodeInfo()
        assertTrue(gameNode.isCheckable)
        assertFalse(gameNode.isChecked)
        assertTrue(gameNode.isClickable)

        gameSwitch.isEnabled = false
        assertFalse(gameRow.createAccessibilityNodeInfo().isEnabled)
        gameSwitch.isEnabled = true
        assertTrue(gameRow.createAccessibilityNodeInfo().isEnabled)

        val sourceRow = page.findViewById<View>(R.id.rowHighlightSourceText)
        val sourceSwitch = sourceRow.findViewById<MaterialSwitch>(R.id.switchRowToggle)
        sourceRow.performClick()
        idle()
        assertFalse(sourceSwitch.isChecked)
        assertFalse(sourceRow.createAccessibilityNodeInfo().isChecked)

        gameRow.performClick()
        idle()
        assertTrue(gameRow.createAccessibilityNodeInfo().isChecked)
        assertTrue(gameSwitch.isChecked)
    }

    @Test fun `theme and accent pickers still render and are untouched by highlight changes`() {
        val page = open()
        val themePicker = page.findViewById<ViewGroup>(R.id.llThemeModePicker)
        val accentPicker = page.findViewById<ViewGroup>(R.id.llAccentPicker)
        assertEquals("three theme modes", 3, themePicker.childCount)
        assertEquals("every accent swatch", AccentColor.values().size, accentPicker.childCount)

        val defaultTheme = Prefs(ctx, TestSecretCodec()).themeMode
        val defaultAccent = Prefs(ctx, TestSecretCodec()).accent
        clickableForLabel(page, ctx.getString(R.string.appearance_marker_underline)).performClick()
        page.findViewById<View>(R.id.rowHighlightGameScreen).performClick()
        idle()

        val stored = Prefs(ctx, TestSecretCodec())
        assertEquals(WordMarkerStyle.UNDERLINE, stored.wordMarkerStyle)
        assertFalse(stored.jitenHighlightOverlay)
        assertEquals("theme unchanged", defaultTheme, stored.themeMode)
        assertEquals("accent unchanged", defaultAccent, stored.accent)
        assertEquals("theme picker intact", 3, themePicker.childCount)
        assertEquals("accent picker intact", AccentColor.values().size, accentPicker.childCount)
    }
}
