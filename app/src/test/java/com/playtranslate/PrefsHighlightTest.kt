package com.playtranslate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PrefsHighlightTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun sp() =
        ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    @Before fun clearPrefs() { sp().edit().clear().commit() }
    @After fun tearDown() { sp().edit().clear().commit() }

    @Test fun `highlight prefs default on`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        assertEquals(WordMarkerStyle.BOXES, prefs.wordMarkerStyle)
        assertTrue(prefs.jitenHighlightOverlay)
        assertTrue(prefs.jitenHighlightSource)
        assertEquals("word_marker_style", Prefs.KEY_WORD_MARKER_STYLE)
        assertEquals("jiten_highlight_overlay", Prefs.KEY_JITEN_HIGHLIGHT_OVERLAY)
        assertEquals("jiten_highlight_source", Prefs.KEY_JITEN_HIGHLIGHT_SOURCE)
        // Existing word-status display flag stays independent and on.
        assertTrue(prefs.jitenShowStatus)
    }

    @Test fun `highlight prefs persist independently of word status`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        prefs.wordMarkerStyle = WordMarkerStyle.UNDERLINE
        prefs.jitenHighlightOverlay = false
        prefs.jitenHighlightSource = false

        val again = Prefs(ctx, TestSecretCodec())
        assertEquals(WordMarkerStyle.UNDERLINE, again.wordMarkerStyle)
        assertFalse(again.jitenHighlightOverlay)
        assertFalse(again.jitenHighlightSource)
        assertTrue("word status chips unaffected", again.jitenShowStatus)
        assertEquals("UNDERLINE", sp().getString("word_marker_style", null))
        assertFalse(sp().getBoolean("jiten_highlight_overlay", true))
        assertFalse(sp().getBoolean("jiten_highlight_source", true))

        again.jitenShowStatus = false
        assertEquals(
            "toggling word status alone leaves highlight flags alone",
            WordMarkerStyle.UNDERLINE,
            Prefs(ctx, TestSecretCodec()).wordMarkerStyle,
        )
    }

    @Test fun `unknown or missing marker style falls back to boxes`() {
        sp().edit().putString("word_marker_style", "UNKNOWN").commit()
        assertEquals(WordMarkerStyle.BOXES, Prefs(ctx, TestSecretCodec()).wordMarkerStyle)
        sp().edit().remove("word_marker_style").commit()
        assertEquals(WordMarkerStyle.BOXES, Prefs(ctx, TestSecretCodec()).wordMarkerStyle)
        assertEquals(WordMarkerStyle.BOXES, WordMarkerStyle.fromKey(null))
        assertEquals(WordMarkerStyle.BOXES, WordMarkerStyle.fromKey("bogus"))
        // Both the enum name and a lowercase spelling are accepted.
        assertEquals(WordMarkerStyle.UNDERLINE, WordMarkerStyle.fromKey("UNDERLINE"))
        assertEquals(WordMarkerStyle.UNDERLINE, WordMarkerStyle.fromKey("underline"))
    }

    @Test fun `observe emits immediate seed and updates for all highlight keys`() = runBlocking {
        val prefs = Prefs(ctx, TestSecretCodec())
        val seeded = CompletableDeferred<Unit>()
        val changed = CompletableDeferred<Unit>()
        var emissions = 0
        val job = launch {
            prefs.observe(
                Prefs.KEY_WORD_MARKER_STYLE,
                Prefs.KEY_JITEN_HIGHLIGHT_OVERLAY,
                Prefs.KEY_JITEN_HIGHLIGHT_SOURCE,
            ).collect {
                emissions++
                if (emissions == 1) seeded.complete(Unit)
                if (emissions == 4) changed.complete(Unit)
            }
        }
        withTimeout(2_000) { seeded.await() }
        prefs.wordMarkerStyle = WordMarkerStyle.UNDERLINE
        prefs.jitenHighlightOverlay = false
        prefs.jitenHighlightSource = false
        withTimeout(2_000) { changed.await() }
        job.cancel()
    }
}
