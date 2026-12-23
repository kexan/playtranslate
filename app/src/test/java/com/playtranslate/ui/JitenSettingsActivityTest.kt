package com.playtranslate.ui

import android.content.Context
import android.graphics.Color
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
import com.playtranslate.compositeOver
import com.playtranslate.themeColor
import com.playtranslate.jiten.JitenCache
import com.playtranslate.jiten.JitenClient
import com.playtranslate.jiten.JitenKey
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.RecordingTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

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

    /** Lets the first state-lock acquisition pass (the resume's session read)
     *  and holds the second (its `syncStats` read) until [release]. */
    private class HoldSecondLockMutex(
        private val release: CompletableDeferred<Unit>,
        private val delegate: Mutex = Mutex(),
    ) : Mutex by delegate {
        private val count = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        override suspend fun lock(owner: Any?) {
            if (count.incrementAndGet() == 2) {
                entered.complete(Unit)
                release.await()
            }
            delegate.lock(owner)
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
        prefs.jitenApiKey = "ak_A"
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
    fun `stale deck picker result after account change shows no error or dialog`() {
        prefs.jitenApiKey = "ak_A"
        transport.respond(200, trackedBody(JitenKey(1, 0)))
        val deckBase = CompletableDeferred<Unit>()
        val deckGate = SignalingGate(deckBase)
        transport.respondDelayed(200, """[{"userStudyDeckId":5,"name":"Mining","deckType":2}]""", deckGate)

        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val root = controller.get().window.decorView
        await("initial sync finished") { transport.calls.size == 1 }
        repeat(5) { Thread.sleep(5); idle() }

        val deckRow = rowFor(ctx.getString(R.string.jiten_settings_deck_row), root)
        deckRow.performClick()
        await("deck request in flight") { deckGate.awaited.isCompleted }
        assertEquals(2, transport.calls.size)

        runBlocking { repo.disconnect().getOrThrow() }
        idle()
        deckBase.complete(Unit)
        repeat(20) {
            Thread.sleep(10)
            idle()
        }
        assertNull("stale deck list must not open a dialog", ShadowAlertDialog.getLatestAlertDialog())
        assertFalse(
            "stale deck failure state must not toast",
            ShadowToast.getTextOfLatestToast() == ctx.getString(R.string.jiten_settings_network_error),
        )
    }

    @Test
    fun `stale sync failure after external account change is not applied to the new account`() {
        prefs.jitenApiKey = "ak_A"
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
    fun `stale sync completion after external account change clears prior account display and failure`() {
        prefs.jitenApiKey = "ak_A"
        // Seed account A's cache with a completed sync so the screen has a
        // count/time display before a later sync fails and another is gated.
        transport.respond(200, trackedBody(JitenKey(1, 0), JitenKey(2, 0)))
        runBlocking { repo.syncKnown(repo.session()!!).getOrThrow() }
        val seeded = runBlocking { repo.syncStats(repo.session()!!)!! }
        transport.calls.clear()

        val syncBase = CompletableDeferred<Unit>()
        val syncGate = SignalingGate(syncBase)
        // Entry sync fails immediately (seeding A's failure banner while the
        // cached count/time remains); the manual sync is held open behind the
        // gate, then the account rotates externally before it completes.
        transport.respond(503, """{}""")
        transport.respondDelayed(503, """{}""", syncGate)
        transport.respond(200, """{"mastered":0}""")

        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val root = controller.get().window.decorView
        val syncRow = rowFor(ctx.getString(R.string.jiten_settings_sync_now), root)
        val failedText = ctx.getString(R.string.jiten_settings_sync_failed)
        await("account A failure banner shown") {
            transport.calls.size == 1 &&
                allViews(root).filterIsInstance<TextView>().any { it.text.toString() == failedText } &&
                syncRow.isEnabled
        }

        syncRow.performClick()
        await("second account A sync in flight") { syncGate.awaited.isCompleted }
        assertEquals(2, transport.calls.size)
        assertFalse("sync row disabled while in flight", syncRow.isEnabled)
        assertTrue(
            "account A's failure banner is on screen before rotation",
            allViews(root).filterIsInstance<TextView>().any { it.text.toString() == failedText },
        )

        runBlocking { repo.connect("ak_B").getOrThrow() }
        idle()
        syncBase.complete(Unit)
        await("stale sync completion reconciled the sync row") { syncRow.isEnabled }
        repeat(10) {
            Thread.sleep(10)
            idle()
        }

        val texts = allViews(root).filterIsInstance<TextView>().map { it.text.toString() }
        assertEquals("ak_B", prefs.jitenApiKey)
        assertFalse(
            "stale account's failure banner must not show under the new account",
            texts.any { it == failedText },
        )
        val seededDone = ctx.getString(
            R.string.jiten_settings_sync_done,
            seeded.trackedCount,
            formatJitenSyncTime(ctx, seeded.lastSyncAt),
        )
        assertFalse(
            "stale account's count/time must not show under the new account",
            texts.any { it == seededDone },
        )
        assertTrue(
            "new account shows its own never-synced state",
            texts.any { it == ctx.getString(R.string.jiten_settings_sync_never) },
        )
    }

    @Test
    fun `manual sync after external account rotation never renders prior account display`() {
        prefs.jitenApiKey = "ak_A"
        // Entry sync for A (2 tracked), validation for B, then the gated
        // manual sync for B (1 tracked).
        transport.respond(200, trackedBody(JitenKey(1, 0), JitenKey(2, 0)))
        transport.respond(200, """{"mastered":0}""")
        val syncBase = CompletableDeferred<Unit>()
        val syncGate = SignalingGate(syncBase)
        transport.respondDelayed(200, trackedBody(JitenKey(9, 0)), syncGate)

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
        val failedText = ctx.getString(R.string.jiten_settings_sync_failed)
        val neverText = ctx.getString(R.string.jiten_settings_sync_never)

        runBlocking { repo.connect("ak_B").getOrThrow() }
        idle()

        syncRow.performClick()
        await("manual sync in flight") { syncGate.awaited.isCompleted }
        assertFalse("sync row disabled while in flight", syncRow.isEnabled)
        val pendingTexts = allViews(root).filterIsInstance<TextView>().map { it.text.toString() }
        assertFalse(
            "account A count/time must not render while B's manual sync is pending",
            pendingTexts.any { it == aDoneText },
        )
        assertFalse(
            "account A failure banner must not render while B's manual sync is pending",
            pendingTexts.any { it == failedText },
        )
        assertTrue(
            "account B shows its never-synced state while pending",
            pendingTexts.any { it == neverText },
        )

        syncBase.complete(Unit)
        await("account B manual sync display") {
            syncRow.isEnabled &&
                allViews(root).filterIsInstance<TextView>().any {
                    it.text.toString().startsWith("1 words tracked")
                }
        }
        repeat(5) { Thread.sleep(5); idle() }
        val completedTexts = allViews(root).filterIsInstance<TextView>().map { it.text.toString() }
        assertFalse(completedTexts.any { it == aDoneText })
        assertFalse(completedTexts.any { it == failedText })
        assertTrue(completedTexts.any { it.startsWith("1 words tracked") })
    }

    @Test
    fun `stale resume does not erase another account's sync display`() {
        prefs.jitenApiKey = "ak_A"
        transport.respond(200, trackedBody(JitenKey(1, 0)))
        controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
        val root = controller.get().window.decorView
        val syncRow = rowFor(ctx.getString(R.string.jiten_settings_sync_now), root)
        await("initial account A sync display") {
            transport.calls.size == 1 &&
                syncRow.isEnabled &&
                allViews(root).filterIsInstance<TextView>().any {
                    it.text.toString().startsWith("1 words tracked")
                }
        }
        repeat(10) { Thread.sleep(5); idle() }

        controller.pause()
        val resumeGate = CompletableDeferred<Unit>()
        val lock = HoldSecondLockMutex(resumeGate)
        repo.stateLock = lock
        controller.resume()
        await("stale resume waiting for stats") { lock.entered.isCompleted }

        // Rotate externally to B and let B publish its own display while A's
        // resume stats load is still held open.
        transport.respond(200, """{"mastered":0}""")
        runBlocking { repo.connect("ak_B").getOrThrow() }
        transport.respond(200, trackedBody(JitenKey(9, 0), JitenKey(10, 0), JitenKey(11, 0)))
        idle()
        syncRow.performClick()
        await("account B sync display") {
            syncRow.isEnabled &&
                allViews(root).filterIsInstance<TextView>().any {
                    it.text.toString().startsWith("3 words tracked")
                }
        }
        val bDisplay = allViews(root).filterIsInstance<TextView>()
            .single { it.text.toString().startsWith("3 words tracked") }
            .text.toString()
        repeat(10) { Thread.sleep(5); idle() }

        // Release A's stale resume: it discards A's result without clearing
        // the display already owned by B.
        resumeGate.complete(Unit)
        repeat(20) {
            Thread.sleep(10)
            idle()
        }

        val texts = allViews(root).filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(
            "stale resume must not erase B's sync display",
            texts.any { it == bDisplay },
        )
    }

    private fun contrastRatio(fg: Int, bg: Int): Double {
        fun channel(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        fun luminance(c: Int) =
            0.2126 * channel(Color.red(c)) +
                0.7152 * channel(Color.green(c)) +
                0.0722 * channel(Color.blue(c))
        val a = luminance(fg)
        val b = luminance(bg)
        return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
    }

    @Test
    fun `disconnect button label meets contrast in light and dark themes`() {
        prefs.jitenApiKey = "ak_A"
        prefs.jitenDeckId = 9
        prefs.jitenDeckName = "Mining"
        prefs.accentName = AccentColor.Aqua.name
        for (mode in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
            prefs.themeMode = mode
            transport.respond(200, trackedBody(JitenKey(1, 0)))
            if (::controller.isInitialized) controller.pause().stop().destroy()
            controller = Robolectric.buildActivity(JitenSettingsActivity::class.java).setup()
            val activity = controller.get()
            val root = activity.window.decorView
            idle()
            val disconnect = allViews(root).filterIsInstance<MaterialButton>().single {
                it.text.toString() == ctx.getString(R.string.jiten_settings_disconnect)
            }
            assertEquals("$mode disconnect visibility", View.VISIBLE, disconnect.visibility)
            assertTrue("$mode disconnect enabled", disconnect.isEnabled)
            val tint = disconnect.backgroundTintList?.defaultColor ?: Color.TRANSPARENT
            val fill = compositeOver(tint, activity.themeColor(R.attr.ptCard))
            val ratio = contrastRatio(disconnect.currentTextColor, fill)
            assertTrue(
                "$mode disconnect label contrast $ratio must be at least 4.5:1",
                ratio >= 4.5,
            )
        }
    }

    @Test
    fun `failed disconnect surfaces storage error and keeps the account connected`() {
        prefs.jitenApiKey = "ak_A"
        prefs.jitenDeckId = 9
        prefs.jitenDeckName = "Mining"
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
        assertTrue(runBlocking { repo.session() != null })
    }

    /** Find the clickable row containing [label]. */
    private fun rowFor(label: String, root: View): View {
        val title = allViews(root).filterIsInstance<TextView>().single { it.text.toString() == label }
        var current: View? = title
        while (current != null && !current.isClickable) current = current.parent as? View
        return requireNotNull(current) { "no clickable row for $label" }
    }
}
