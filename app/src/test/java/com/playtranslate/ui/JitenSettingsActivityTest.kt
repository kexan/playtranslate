package com.playtranslate.ui

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.TestSecretCodec
import com.playtranslate.jiten.JitenCache
import com.playtranslate.jiten.JitenClient
import com.playtranslate.jiten.JitenKey
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.RecordingTransport
import kotlinx.coroutines.CompletableDeferred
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
import java.io.File
import java.nio.file.Files

/**
 * [JitenSettingsActivity]'s account transitions, with a real [JitenRepository]
 * over a gated transport. The page's test seams supply a reversible-codec
 * prefs and that repository so no test touches the real keystore or network.
 */
@RunWith(RobolectricTestRunner::class)
class JitenSettingsActivityTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val transport = RecordingTransport()
    private lateinit var dir: File
    private lateinit var prefs: Prefs
    private lateinit var repo: JitenRepository
    private lateinit var controller: ActivityController<JitenSettingsActivity>

    /** Signals when the gated transport response has been entered (the call is
     *  recorded and in flight) before awaiting the delegate gate. */
    @OptIn(kotlinx.coroutines.InternalForInheritanceCoroutinesApi::class)
    private class SignalingGate(
        private val delegate: CompletableDeferred<Unit>,
    ) : CompletableDeferred<Unit> by delegate {
        val awaited = CompletableDeferred<Unit>()
        override suspend fun await(): Unit {
            awaited.complete(Unit)
            delegate.await()
        }
    }

    @Before
    fun setUp() {
        clearPrefs()
        dir = Files.createTempDirectory("jiten-settings").toFile()
        prefs = Prefs(ctx, TestSecretCodec())
        repo = JitenRepository(
            prefs,
            JitenClient(transport),
            JitenCache(File(dir, "cache.json")),
        )
        JitenSettingsActivity.prefsOverrideForTest = prefs
        JitenSettingsActivity.repositoryOverrideForTest = repo
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
        JitenSettingsActivity.prefsOverrideForTest = null
        JitenSettingsActivity.repositoryOverrideForTest = null
        clearPrefs()
        dir.deleteRecursively()
    }

    private fun clearPrefs() {
        ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Idles the main looper until [condition] holds; IO-dispatched work runs
     *  on a real thread, so a small bounded wait lets it arrive. */
    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(5)
            idle()
        }
        idle()
    }

    private fun allViews(root: View): List<View> =
        if (root is ViewGroup) {
            listOf(root) + (0 until root.childCount).flatMap { allViews(root.getChildAt(it)) }
        } else {
            listOf(root)
        }

    private fun trackedBody(vararg keys: JitenKey): String =
        keys.joinToString(",", "[", "]") {
            """{"wordId":${it.wordId},"readingIndex":${it.readingIndex}}"""
        }

    /** The bug this pins: connecting a replacement key while an entry sync is
     *  still in flight let the old sync's account-changed failure mark the
     *  newly connected account as "Sync failed" and never started a sync for
     *  the new account. The connection must cancel and await the old sync and
     *  then sync the new account's session. */
    @Test
    fun `replacement connect cancels and awaits an in flight sync then syncs the new account`() {
        prefs.jitenApiKey = "ak_old"
        val oldSyncBase = CompletableDeferred<Unit>()
        val oldSyncGate = SignalingGate(oldSyncBase)
        transport.respondDelayed(200, trackedBody(JitenKey(1, 0)), oldSyncGate)
        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(JitenKey(9, 0)))

        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val activity = controller.get()
        idle()
        await("old account entry sync in flight") {
            transport.calls.size == 1 && oldSyncGate.awaited.isCompleted
        }
        assertFalse("the old sync is held open", oldSyncBase.isCompleted)

        val root = activity.window.decorView
        val input = allViews(root).filterIsInstance<EditText>().single()
        val connect = allViews(root).filterIsInstance<MaterialButton>().single {
            it.text.toString() == ctx.getString(R.string.jiten_settings_connect)
        }
        input.setText("ak_new")
        connect.performClick()

        // The old sync is still gated open, but the new account's sync must
        // start anyway: validate (call 2), then the new session's sync (call 3).
        await("new account sync after replacement connect") {
            transport.calls.size == 3
        }
        val expectedDone = ctx.getString(R.string.jiten_settings_sync_done, 1)
        await("new account sync status") {
            allViews(root).filterIsInstance<TextView>().any { it.text.toString() == expectedDone }
        }

        assertEquals("ak_new", prefs.jitenApiKey)
        assertEquals(
            "the new account's sync is the last request and carries its key",
            "ak_new",
            transport.calls.last().headers["X-Api-Key"],
        )
        assertFalse(
            "the old sync's failure must not show for the new account",
            allViews(root).filterIsInstance<TextView>().any {
                it.text.toString() == ctx.getString(R.string.jiten_settings_sync_failed)
            },
        )
        // Release the old gate only after asserting; the cancelled old sync
        // must not bring back a failure state.
        oldSyncBase.complete(Unit)
        repeat(5) {
            Thread.sleep(5)
            idle()
        }
        assertTrue(
            allViews(root).filterIsInstance<TextView>().any { it.text.toString() == expectedDone },
        )
        assertFalse(
            allViews(root).filterIsInstance<TextView>().any {
                it.text.toString() == ctx.getString(R.string.jiten_settings_sync_failed)
            },
        )
    }
}
