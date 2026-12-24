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
    private fun stored() = Prefs(ctx, TestSecretCodec())

    private fun open(): AppearanceSettingsActivity {
        val controller = Robolectric.buildActivity(AppearanceSettingsActivity::class.java).setup()
        controllers += controller
        idle()
        return controller.get()
    }

    private fun reopen(): AppearanceSettingsActivity {
        controllers.removeAt(controllers.lastIndex).pause().stop().destroy()
        return open()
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

    private fun row(page: AppearanceSettingsActivity, id: Int): View = page.findViewById(id)
    private fun toggle(page: AppearanceSettingsActivity, id: Int): MaterialSwitch =
        row(page, id).findViewById(R.id.switchRowToggle)

    private fun marker(page: AppearanceSettingsActivity, style: WordMarkerStyle): View =
        clickableForLabel(
            page,
            ctx.getString(
                if (style == WordMarkerStyle.BOXES) R.string.appearance_marker_boxes
                else R.string.appearance_marker_underline,
            ),
        )

    @Test fun `highlight switches default on and boxes is the default marker style`() {
        val page = open()
        assertTrue(toggle(page, R.id.rowHighlightGameScreen).isChecked)
        assertTrue(toggle(page, R.id.rowHighlightSourceText).isChecked)
        assertTrue("Boxes is the default style", marker(page, WordMarkerStyle.BOXES).isSelected)
        assertFalse(marker(page, WordMarkerStyle.UNDERLINE).isSelected)
    }

    @Test fun `highlight switches persist independently and render stored values on reopen`() {
        val page = open()
        row(page, R.id.rowHighlightGameScreen).performClick()
        idle()
        assertFalse(toggle(page, R.id.rowHighlightGameScreen).isChecked)
        assertFalse(stored().jitenHighlightOverlay)
        assertTrue("source switch untouched", stored().jitenHighlightSource)
        assertTrue("word status chips untouched", stored().jitenShowStatus)

        row(page, R.id.rowHighlightSourceText).performClick()
        idle()
        assertFalse(toggle(page, R.id.rowHighlightSourceText).isChecked)
        assertFalse(stored().jitenHighlightSource)

        // Turn game highlight back on and reopen: both stored values render.
        row(page, R.id.rowHighlightGameScreen).performClick()
        idle()
        assertTrue(stored().jitenHighlightOverlay)
        assertFalse(stored().jitenHighlightSource)
        val reopened = reopen()
        assertTrue(toggle(reopened, R.id.rowHighlightGameScreen).isChecked)
        assertFalse(toggle(reopened, R.id.rowHighlightSourceText).isChecked)

        // Marker tiles write the pref and update selection without recreate.
        val boxes = marker(reopened, WordMarkerStyle.BOXES)
        val underline = marker(reopened, WordMarkerStyle.UNDERLINE)
        assertTrue(boxes.isSelected)
        val activityBefore = controllers.last().get()
        underline.performClick()
        idle()
        assertEquals(WordMarkerStyle.UNDERLINE, stored().wordMarkerStyle)
        assertTrue(underline.isSelected && !boxes.isSelected)
        assertTrue("tile click does not recreate", activityBefore === controllers.last().get() && !activityBefore.isDestroyed && !activityBefore.isFinishing)
        boxes.performClick()
        idle()
        assertEquals(WordMarkerStyle.BOXES, stored().wordMarkerStyle)
        assertTrue(boxes.isSelected && !underline.isSelected)

        stored().wordMarkerStyle = WordMarkerStyle.UNDERLINE
        val markerReopened = reopen()
        assertTrue(marker(markerReopened, WordMarkerStyle.UNDERLINE).isSelected)
        assertFalse(marker(markerReopened, WordMarkerStyle.BOXES).isSelected)
    }

    @Test fun `highlight switch rows expose one labeled checkable control to accessibility`() {
        val page = open()
        val rows = listOf(
            R.id.rowHighlightGameScreen to ctx.getString(R.string.appearance_highlight_game_screen),
            R.id.rowHighlightSourceText to ctx.getString(R.string.appearance_highlight_source_text),
        )
        for ((rowId, title) in rows) {
            val row = row(page, rowId)
            val switch = toggle(page, rowId)
            assertEquals(
                "the visual switch is hidden so the row is the single control",
                View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                switch.importantForAccessibility,
            )
            val node = row.createAccessibilityNodeInfo()
            assertEquals(title, node.contentDescription.toString())
            assertTrue(node.isCheckable && node.isChecked && node.isClickable && node.isEnabled)
            assertTrue(
                "row exposes a click action",
                node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK) ||
                    (node.actions and AccessibilityNodeInfo.ACTION_CLICK) != 0,
            )
        }
        val gameRow = row(page, R.id.rowHighlightGameScreen)
        val gameSwitch = toggle(page, R.id.rowHighlightGameScreen)
        gameRow.performClick()
        idle()
        assertFalse(gameSwitch.isChecked)
        val gameNode = gameRow.createAccessibilityNodeInfo()
        assertTrue(gameNode.isCheckable && gameNode.isClickable && !gameNode.isChecked)
        gameSwitch.isEnabled = false
        assertFalse(gameRow.createAccessibilityNodeInfo().isEnabled)
        gameSwitch.isEnabled = true
        assertTrue(gameRow.createAccessibilityNodeInfo().isEnabled)

        val sourceRow = row(page, R.id.rowHighlightSourceText)
        val sourceSwitch = toggle(page, R.id.rowHighlightSourceText)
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

        val prefs = stored()
        val defaultTheme = prefs.themeMode
        val defaultAccent = prefs.accent
        marker(page, WordMarkerStyle.UNDERLINE).performClick()
        row(page, R.id.rowHighlightGameScreen).performClick()
        idle()

        val after = stored()
        assertEquals(WordMarkerStyle.UNDERLINE, after.wordMarkerStyle)
        assertFalse(after.jitenHighlightOverlay)
        assertEquals("theme unchanged", defaultTheme, after.themeMode)
        assertEquals("accent unchanged", defaultAccent, after.accent)
        assertEquals("theme picker intact", 3, themePicker.childCount)
        assertEquals("accent picker intact", AccentColor.values().size, accentPicker.childCount)
    }
}
