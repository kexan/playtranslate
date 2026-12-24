package com.playtranslate.ui

import android.content.Context
import android.os.Looper
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.TestSecretCodec
import com.playtranslate.jiten.JitenCache
import com.playtranslate.jiten.JitenClient
import com.playtranslate.jiten.JitenKey
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.RecordingTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowToast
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
        assertTrue(prefs.replaceJitenAccount("ak_old", -1, ""))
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
        fun isSyncDoneText(text: String): Boolean = text.startsWith("1 words tracked")
        await("new account sync status") {
            allViews(root).filterIsInstance<TextView>().any { isSyncDoneText(it.text.toString()) }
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
            allViews(root).filterIsInstance<TextView>().any { isSyncDoneText(it.text.toString()) },
        )
        assertFalse(
            allViews(root).filterIsInstance<TextView>().any {
                it.text.toString() == ctx.getString(R.string.jiten_settings_sync_failed)
            },
        )
    }

    @Test
    fun `sync row shows tracked count alongside last sync time`() {
        assertTrue(prefs.replaceJitenAccount("ak_A", -1, ""))
        // 2026-12-17 14:35 UTC.
        val lastSyncMs = 1_797_527_700_000L
        prefs.jitenCommitForTest = null
        transport.respond(200, trackedBody(JitenKey(1, 0), JitenKey(2, 0)))
        // Seed a completed sync with a fixed clock via the repository/cache.
        runBlocking {
            val newRepo = JitenRepository(
                prefs,
                JitenClient(transport),
                JitenCache(File(dir, "cache.json")),
                clock = { lastSyncMs },
            )
            // Replace the injected repo for this test's activity.
            repo = newRepo
            JitenSettingsActivity.repositoryOverrideForTest = newRepo
            newRepo.syncKnown(newRepo.session()!!).getOrThrow()
        }
        transport.calls.clear()
        transport.respond(200, trackedBody(JitenKey(1, 0), JitenKey(2, 0)))
        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val root = controller.get().window.decorView
        val expectedTime = formatJitenSyncTime(ctx, lastSyncMs)
        val expected = ctx.getString(R.string.jiten_settings_sync_done, 2, expectedTime)
        await("sync row with count and time") {
            allViews(root).filterIsInstance<TextView>().any { it.text.toString() == expected }
        }
    }

    @Test
    fun `stale sync failure after external account change is not applied to the new account`() {
        assertTrue(prefs.replaceJitenAccount("ak_A", -1, ""))
        val syncBase = CompletableDeferred<Unit>()
        val syncGate = SignalingGate(syncBase)
        transport.respondDelayed(503, """{}""", syncGate)
        transport.respond(200, """{"mastered":0}""")

        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val root = controller.get().window.decorView
        await("old account sync in flight") { syncGate.awaited.isCompleted }

        runBlocking { repo.connect("ak_B").getOrThrow() }
        idle()
        syncBase.complete(Unit)
        repeat(20) {
            Thread.sleep(10)
            idle()
        }

        assertEquals("ak_B", prefs.jitenApiKey)
        assertFalse(
            "stale sync failure must not show for the new account",
            allViews(root).filterIsInstance<TextView>().any {
                it.text.toString() == ctx.getString(R.string.jiten_settings_sync_failed)
            },
        )
    }

    @Test
    fun `account change during sync with null stats clears prior account display`() {
        assertTrue(prefs.replaceJitenAccount("ak_A", -1, ""))
        transport.respond(200, trackedBody(JitenKey(1, 0), JitenKey(2, 0)))
        val syncBase = CompletableDeferred<Unit>()
        val syncGate = SignalingGate(syncBase)
        transport.respondDelayed(200, trackedBody(JitenKey(3, 0)), syncGate)
        transport.respond(200, """{"mastered":0}""")

        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val root = controller.get().window.decorView
        val syncRow = rowFor(ctx.getString(R.string.jiten_settings_sync_now), root)
        await("account A sync display") {
            transport.calls.size == 1 &&
                syncRow.isEnabled &&
                allViews(root).filterIsInstance<TextView>().any {
                    it.text.toString().startsWith("2 words tracked")
                }
        }
        val aDoneText = allViews(root).filterIsInstance<TextView>()
            .single { it.text.toString().startsWith("2 words tracked") }
            .text.toString()

        syncRow.performClick()
        await("account A manual sync in flight") { syncGate.awaited.isCompleted }
        assertEquals(2, transport.calls.size)

        runBlocking { repo.connect("ak_B").getOrThrow() }
        idle()
        syncBase.complete(Unit)
        await("manual sync settled after account change") { syncRow.isEnabled }

        val texts = allViews(root).filterIsInstance<TextView>().map { it.text.toString() }
        assertEquals("ak_B", prefs.jitenApiKey)
        assertFalse(
            "stale account count/time must not remain after null sync stats",
            texts.any { it == aDoneText },
        )
        assertFalse(
            "stale account failure must not appear after null sync stats",
            texts.any { it == ctx.getString(R.string.jiten_settings_sync_failed) },
        )
        assertTrue(
            "new account shows its own never-synced state",
            texts.any { it == ctx.getString(R.string.jiten_settings_sync_never) },
        )
    }

    @Test
    fun `failed disconnect surfaces storage error and keeps the account connected`() {
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining", true))
        transport.respond(200, trackedBody(JitenKey(1, 0)))

        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val root = controller.get().window.decorView
        await("initial sync call") { transport.calls.size == 1 }
        repeat(5) { Thread.sleep(5); idle() }

        prefs.jitenCommitForTest = { false }
        try {
            val disconnect = allViews(root).filterIsInstance<MaterialButton>().single {
                it.text.toString() == ctx.getString(R.string.jiten_settings_disconnect)
            }
            disconnect.performClick()
            await("storage error toast") {
                ShadowToast.getTextOfLatestToast() ==
                    ctx.getString(R.string.jiten_settings_storage_error)
            }
        } finally {
            prefs.jitenCommitForTest = null
        }
        assertEquals("ak_A", prefs.jitenApiKey)
        assertEquals(9, prefs.jitenDeckId)
        assertEquals("Mining", prefs.jitenDeckName)
        assertTrue(prefs.jitenDeckIsActive)
        assertTrue(runBlocking { repo.session() != null })
    }

    @Test
    fun `deck fetch marks an inactive stored deck inactive and offers no inactive deck`() {
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining", true))
        transport.respond(200, trackedBody())
        transport.respond(
            200,
            """[{"userStudyDeckId":9,"name":"Mining","deckType":2,"isActive":false}]""",
        )
        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val root = controller.get().window.decorView
        await("initial sync call") { transport.calls.size == 1 }
        assertTrue(prefs.jitenDeckIsActive)

        rowFor(ctx.getString(R.string.jiten_settings_deck_row), root).performClick()
        await("deck fetch call") { transport.calls.size == 2 }
        await("no active static decks toast") {
            ShadowToast.getTextOfLatestToast() ==
                ctx.getString(R.string.jiten_settings_no_static_decks)
        }
        assertFalse(prefs.jitenDeckIsActive)
    }

    @Test
    fun `use two grades switch toggles, persists, and renders the stored value`() {
        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        var root = controller.get().window.decorView
        val label = ctx.getString(R.string.jiten_settings_use_two_grades)
        val row = rowFor(label, root)
        val toggle = allViews(row).filterIsInstance<MaterialSwitch>().single()
        assertFalse(toggle.isChecked)
        assertFalse(prefs.jitenUseTwoGrades)

        row.performClick()
        idle()
        assertTrue(toggle.isChecked)
        assertTrue(prefs.jitenUseTwoGrades)
        assertTrue(
            ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)
                .getBoolean("jiten_use_two_grades", false),
        )
        assertTrue(Prefs(ctx, TestSecretCodec()).jitenUseTwoGrades)

        row.performClick()
        idle()
        assertFalse(toggle.isChecked)
        assertFalse(prefs.jitenUseTwoGrades)

        prefs.jitenUseTwoGrades = true
        controller.pause().stop().destroy()
        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        root = controller.get().window.decorView
        val reopened = rowFor(label, root)
        assertTrue(allViews(reopened).filterIsInstance<MaterialSwitch>().single().isChecked)
    }

    @Test
    fun `api key field stays masked after typing rendering and recreation`() {
        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        fun apiKeyInput(): EditText =
            allViews(controller.get().window.decorView).filterIsInstance<EditText>().single()

        var input = apiKeyInput()
        assertTrue(
            "api key field starts with password transformation",
            input.transformationMethod is PasswordTransformationMethod,
        )

        input.setText("ak_secret")
        input.append("!")
        idle()
        assertTrue(
            "api key remains password-masked after typing",
            input.transformationMethod is PasswordTransformationMethod,
        )
        assertEquals("ak_secret!", input.text.toString())

        // Toggle a display switch to force a render pass.
        val row = rowFor(ctx.getString(R.string.jiten_settings_show_status), controller.get().window.decorView)
        row.performClick()
        idle()
        input = apiKeyInput()
        assertTrue(
            "api key remains password-masked after render",
            input.transformationMethod is PasswordTransformationMethod,
        )

        controller.recreate()
        idle()
        input = apiKeyInput()
        assertTrue(
            "api key remains password-masked after recreation",
            input.transformationMethod is PasswordTransformationMethod,
        )
        input.setText("ak_after_rotate")
        idle()
        assertTrue(
            "api key remains password-masked after setText post-recreation",
            input.transformationMethod is PasswordTransformationMethod,
        )
    }

    /** Find the clickable row containing [label]. */
    private fun rowFor(label: String, root: View): View {
        val title = allViews(root).filterIsInstance<TextView>().single { it.text.toString() == label }
        var current: View? = title
        while (current != null && !current.isClickable) current = current.parent as? View
        return requireNotNull(current) { "no clickable row for $label" }
    }
}
