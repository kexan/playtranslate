package com.playtranslate.jiten

import android.content.Context
import android.os.Looper
import android.view.ContextThemeWrapper
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.core.view.isVisible
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.TestSecretCodec
import com.playtranslate.language.SourceLangId
import com.playtranslate.ui.FlowLayout
import com.playtranslate.ui.JitenChips
import com.playtranslate.ui.JitenWordDetail
import com.playtranslate.ui.JitenWordMembership
import com.playtranslate.ui.loadJitenChips
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class JitenChipsTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val dir: File = Files.createTempDirectory("jiten-chips").toFile()
    private val cacheFile = File(dir, "cache.json")
    private val transport = RecordingTransport()
    private var now = 1000L
    private lateinit var prefs: Prefs
    private lateinit var cache: JitenCache
    private lateinit var repo: JitenRepository
    private val identity = JitenWordIdentity(10, "食べる", "たべる", "食べる")
    private val key = JitenKey(10, 0)

    @Before
    fun setUp() {
        sp().edit().clear().commit()
        prefs = Prefs(ctx, TestSecretCodec())
        cache = JitenCache(cacheFile)
        repo = JitenRepository(prefs, JitenClient(transport), cache, clock = { now })
    }

    @After
    fun tearDown() {
        sp().edit().clear().commit()
        dir.deleteRecursively()
    }

    private fun sp() = ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            idle()
            if (done()) return
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    private fun themedPillRow(): FlowLayout =
        FlowLayout(ContextThemeWrapper(ctx, R.style.Theme_PlayTranslate))

    private fun configure(key: String = "ak_test") {
        assertTrue(prefs.replaceJitenAccount(key, -1, ""))
        prefs.jitenDeckId = 9
        prefs.jitenDeckIsActive = true
        prefs.jitenShowStatus = true
        prefs.jitenShowFrequency = true
    }

    private fun resolvedBody(wordId: Int, word: String, reading: String, readingIndex: Int): String =
        """{"resolved":[{"word":"$word","reading":"$reading","wordId":$wordId,"readingIndex":$readingIndex}]}"""

    private fun lookupBody(vararg states: Int, decks: List<Int> = emptyList()): String =
        jitenLookupBody(states.toList(), decks)

    private fun frequencyBody(rank: Int): String =
        """{"global":{"rank":$rank,"percentage":0.12,"amount":7}}"""

    private fun seedResolved(session: JitenSession) {
        cache.bindOwner(session.owner)
        cache.putResolved(session.owner, JitenCache.resolveKey(identity), key)
    }

    @Test
    fun `loads authoritative status combination and frequency`() = runBlocking {
        configure()
        val session = repo.session()!!
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(5, 7))
        transport.respond(200, frequencyBody(42))

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(key, chips.key)
        assertEquals(listOf(JitenStatusKind.MASTERED, JitenStatusKind.SUSPENDED), chips.status)
        assertEquals(JitenStatusAction.NONE, chips.action)
        assertEquals(42, chips.frequencyRank)
        assertTrue(chips.inJiten)
        assertTrue(chips.membershipKnown)
    }

    @Test
    fun `authoritative new offers master action`() = runBlocking {
        configure()
        prefs.jitenShowFrequency = false
        val session = repo.session()!!
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(0))

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(listOf(JitenStatusKind.NEW), chips.status)
        assertEquals(JitenStatusAction.MASTER, chips.action)
        assertFalse(chips.inJiten)
        assertTrue(chips.membershipKnown)
    }

    @Test
    fun `show status off skips status display but still loads membership and frequency`() = runBlocking {
        configure()
        prefs.jitenShowStatus = false
        val session = repo.session()!!
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, frequencyBody(42))

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(key, chips.key)
        assertEquals(emptyList<JitenStatusKind>(), chips.status)
        assertEquals(JitenStatusAction.NONE, chips.action)
        assertEquals(42, chips.frequencyRank)
        assertFalse(chips.inJiten)
        assertTrue(chips.membershipKnown)
        assertEquals(1, transport.calls.count { it.url.endsWith("/reader/lookup-vocabulary") })
    }

    @Test
    fun `both display flags off still loads membership without rendering chips`() = runBlocking {
        configure()
        prefs.jitenShowStatus = false
        prefs.jitenShowFrequency = false
        val session = repo.session()!!
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(0, decks = listOf(9)))

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(key, chips.key)
        assertEquals(emptyList<JitenStatusKind>(), chips.status)
        assertEquals(JitenStatusAction.NONE, chips.action)
        assertNull(chips.frequencyRank)
        assertTrue("static deck membership counts as in Jiten", chips.inJiten)
        assertTrue(chips.membershipKnown)
        assertEquals(2, transport.calls.size)
    }

    @Test
    fun `failed lookup with display flags off leaves membership unknown`() = runBlocking {
        configure()
        prefs.jitenShowStatus = false
        prefs.jitenShowFrequency = false
        val session = repo.session()!!
        seedResolved(session)
        transport.respond(503, """{}""")

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(key, chips.key)
        assertEquals(emptyList<JitenStatusKind>(), chips.status)
        assertFalse(chips.inJiten)
        assertFalse(chips.membershipKnown)
    }

    @Test
    fun `attach reports membership and session binding when display flags are off`() {
        configure()
        prefs.jitenShowStatus = false
        prefs.jitenShowFrequency = false
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(0, decks = listOf(9)))
        val pillRow = themedPillRow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val updates = mutableListOf<JitenWordMembership>()
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
                onJitenMembershipChanged = { updates += it },
            )
            awaitUntil("membership callback") { updates.isNotEmpty() }
            val update = updates.single()
            assertTrue(update.known)
            assertTrue(update.inJiten)
            assertEquals(repo.currentAccountGeneration(), update.session?.generation)
            assertEquals(9, update.session?.deckId)
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG))
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.FREQUENCY_CHIP_TAG))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `blank api key returns empty`() = runBlocking {
        configure()
        val session = repo.session()!!
        assertTrue(prefs.replaceJitenAccount("", -1, ""))

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(JitenChips(), chips)
        assertTrue(transport.calls.isEmpty())
    }

    @Test
    fun `missing identity returns empty`() = runBlocking {
        configure()
        val session = repo.session()!!

        val chips = loadJitenChips(repo, session, prefs, null)

        assertEquals(JitenChips(), chips)
        assertTrue(transport.calls.isEmpty())
    }

    @Test
    fun `mismatched resolve or wrong echoed pair yields empty chips`() = runBlocking {
        configure()
        val session = repo.session()!!

        transport.respond(200, resolvedBody(11, "食べる", "たべる", 0))
        assertEquals(JitenChips(), loadJitenChips(repo, session, prefs, identity))

        transport.respond(200, resolvedBody(10, "飲む", "たべる", 0))
        assertEquals(JitenChips(), loadJitenChips(repo, session, prefs, identity))

        transport.respond(200, resolvedBody(10, "食べる", "のむ", 0))
        assertEquals(JitenChips(), loadJitenChips(repo, session, prefs, identity))
    }

    @Test
    fun `missing reading index yields no chips or cache entry and no status request`() = runBlocking {
        configure()
        prefs.jitenShowFrequency = false
        val session = repo.session()!!
        transport.respond(200, """{"resolved":[{"word":"食べる","reading":"たべる","wordId":10}]}""")

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(JitenChips(), chips)
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(identity)))
        assertEquals(1, transport.calls.size)
        assertTrue(transport.calls.none { it.url.endsWith("/reader/lookup-vocabulary") })
    }

    @Test
    fun `status failure shows synced tracked chip and nothing when untracked`() = runBlocking {
        configure()
        prefs.jitenShowFrequency = false
        val session = repo.session()!!
        seedResolved(session)
        cache.replaceTracked(session.owner, listOf(key), now)

        transport.respond(503, """{}""")
        val tracked = loadJitenChips(repo, session, prefs, identity)

        assertEquals(key, tracked.key)
        assertEquals(listOf(JitenStatusKind.TRACKED), tracked.status)
        assertEquals(JitenStatusAction.NONE, tracked.action)
        assertNull(tracked.frequencyRank)
        assertTrue(tracked.inJiten)
        assertFalse("failed lookup leaves membership unknown", tracked.membershipKnown)

        cache.replaceTracked(session.owner, emptyList(), now)
        transport.respond(503, """{}""")
        val untracked = loadJitenChips(repo, session, prefs, identity)

        assertEquals(key, untracked.key)
        assertEquals(emptyList<JitenStatusKind>(), untracked.status)
        assertEquals(JitenStatusAction.NONE, untracked.action)
        assertFalse(untracked.inJiten)
        assertFalse(untracked.membershipKnown)
    }

    @Test
    fun `status failure after cached states is display only`() = runBlocking {
        configure()
        prefs.jitenShowFrequency = false
        val session = repo.session()!!
        seedResolved(session)
        cache.putStates(session.owner, key, listOf(1))
        transport.respond(503, """{}""")

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(key, chips.key)
        assertEquals(listOf(JitenStatusKind.LEARNING), chips.status)
        assertEquals(JitenStatusAction.NONE, chips.action)
        assertEquals(listOf(1), cache.states(session.owner, key))
        assertTrue(chips.inJiten)
        assertFalse("fallback is not authoritative membership", chips.membershipKnown)
    }

    @Test
    fun `revoked key with cached states is not actionable and keeps cache unchanged`() = runBlocking {
        configure()
        prefs.jitenShowFrequency = false
        val session = repo.session()!!
        seedResolved(session)
        cache.putStates(session.owner, key, listOf(1))
        transport.respond(401, """{"secret":"revoked"}""")

        val chips = loadJitenChips(repo, session, prefs, identity)

        assertEquals(key, chips.key)
        assertEquals(listOf(JitenStatusKind.LEARNING), chips.status)
        assertEquals(JitenStatusAction.NONE, chips.action)
        assertEquals(listOf(1), cache.states(session.owner, key))
        assertTrue(chips.inJiten)
        assertFalse(chips.membershipKnown)
    }

    @Test
    fun `rotation between status and frequency returns empty chips`() = runBlocking {
        configure()
        val session = repo.session()!!
        val gate = CompletableDeferred<Unit>()
        val frequencyEntered = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(5))
        transport.respondDelayed(200, frequencyBody(42), gate) {
            frequencyEntered.complete(Unit)
        }

        val job = async(Dispatchers.Default) { loadJitenChips(repo, session, prefs, identity) }
        withTimeout(5_000) { frequencyEntered.await() }

        repo.disconnect()
        gate.complete(Unit)
        val chips = withTimeout(5_000) { job.await() }

        assertEquals(JitenChips(), chips)
    }

    @Test
    fun `attach with corrupted deck preference completes without throwing and renders no chips`() {
        configure()
        sp().edit().putString("jiten_deck_id", "not-an-int").commit()
        val pillRow = themedPillRow()
        var failure: Throwable? = null
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Main.immediate +
                CoroutineExceptionHandler { _, e -> failure = e },
        )
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
            )
            awaitUntil("attach coroutine done with corrupted deck preference") {
                scope.coroutineContext[Job]!!.children.none { it.isActive }
            }
            assertNull("corrupted session load must not throw", failure)
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG))
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG))
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.FREQUENCY_CHIP_TAG))
            assertTrue(transport.calls.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `attach renders passive status pill and a visibly named master action pill`() {
        configure()
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(0))
        transport.respond(200, frequencyBody(42))
        val pillRow = themedPillRow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
            )
            awaitUntil("status, action and frequency chips") {
                pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG) != null &&
                    pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) != null &&
                    pillRow.findViewWithTag<TextView>(JitenWordDetail.FREQUENCY_CHIP_TAG) != null
            }
            val statusPill = pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)!!
            val actionPill = pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!
            val frequencyPill = pillRow.findViewWithTag<TextView>(JitenWordDetail.FREQUENCY_CHIP_TAG)!!
            assertEquals("Jiten: New", statusPill.text.toString())
            assertFalse("status pill is passive", statusPill.hasOnClickListeners())
            assertFalse(statusPill.isClickable)
            assertNull(statusPill.contentDescription)
            assertEquals("Master in Jiten", actionPill.text.toString())
            assertTrue(actionPill.isClickable)
            assertEquals("Jiten #42", frequencyPill.text.toString())
            assertFalse(frequencyPill.isClickable)

            transport.respond(200, lookupBody(0))
            transport.respond(200, "{}")
            transport.respond(200, lookupBody(5))
            actionPill.performClick()
            awaitUntil("status pill updated after mastering") {
                statusPill.text.toString() == "Jiten: Mastered" &&
                    actionPill.text.toString() == "Unmaster in Jiten"
            }
            val write = transport.calls.single { it.url.endsWith("/srs/set-vocabulary-state") }
            assertTrue(write.body.orEmpty().contains("\"wordId\":10"))
            assertTrue(write.body.orEmpty().contains("\"readingIndex\":0"))
            assertTrue(write.body.orEmpty().contains("\"state\":\"neverForget-add\""))
            assertEquals("Mastered in Jiten", ShadowToast.getTextOfLatestToast())
            assertTrue(actionPill.isClickable)
            assertTrue(actionPill.isEnabled)
            assertFalse("status pill remains passive", statusPill.hasOnClickListeners())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `rejected live re-check 401 removes the action pill and leaves status display only`() {
        configure()
        prefs.jitenShowFrequency = false
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(0))
        val pillRow = themedPillRow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
            )
            awaitUntil("action pill before click") {
                pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) != null
            }
            val statusPill = pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)!!
            val actionPill = pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!
            transport.respond(401, """{"secret":"revoked"}""")
            actionPill.performClick()
            awaitUntil("action pill removed after 401") {
                pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) == null
            }
            assertEquals("Jiten: New", statusPill.text.toString())
            assertFalse(statusPill.hasOnClickListeners())
            assertFalse(statusPill.isClickable)
            assertEquals(
                ctx.getString(R.string.jiten_status_update_failed),
                ShadowToast.getTextOfLatestToast(),
            )
            assertTrue(
                transport.calls.none { it.url.endsWith("/srs/set-vocabulary-state") },
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `unknown state code is not actionable and never clicks a write`() {
        configure()
        prefs.jitenShowFrequency = false
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(99))
        val pillRow = themedPillRow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
            )
            val job = scope.coroutineContext[Job]!!.children.single()
            awaitUntil("attach done with unknown state") { job.isCompleted }
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG))
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG))
            assertTrue(
                transport.calls.none { it.url.endsWith("/srs/set-vocabulary-state") },
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `unsupported live re-check state leaves no empty status pill and no action`() {
        configure()
        prefs.jitenShowFrequency = false
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(0))
        val pillRow = themedPillRow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
            )
            awaitUntil("action pill before click") {
                pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) != null
            }
            val actionPill = pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG)!!
            assertEquals(
                "Jiten: New",
                pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)!!.text.toString(),
            )
            // The live re-check answers only an unsupported state code, so the
            // write is refused and the action disappears.
            transport.respond(200, lookupBody(99))
            actionPill.performClick()
            awaitUntil("action and status pills removed after unsupported live state") {
                pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) == null &&
                    pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG) == null
            }
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG))
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG))
            assertFalse("empty pill row is hidden", pillRow.isVisible)
            assertTrue(
                transport.calls.none { it.url.endsWith("/srs/set-vocabulary-state") },
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `attach clears rendered chips when the account changes`() {
        configure()
        prefs.jitenShowFrequency = false
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(0))
        val pillRow = themedPillRow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
            )
            awaitUntil("status and action chips rendered") {
                pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG) != null &&
                    pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) != null
            }

            runBlocking { repo.disconnect().getOrThrow() }
            awaitUntil("account change clears chips") {
                pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG) == null &&
                    pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG) == null &&
                    !pillRow.isVisible
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `attach renders display only status without click`() = runBlocking {
        configure()
        prefs.jitenShowFrequency = false
        val session = repo.session()!!
        seedResolved(session)
        cache.putStates(session.owner, key, listOf(1))
        transport.respond(503, """{}""")
        val pillRow = themedPillRow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
            )
            awaitUntil("display only status pill") {
                pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG) != null
            }
            val pill = pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG)!!
            assertEquals("Jiten: Learning", pill.text.toString())
            assertFalse(pill.isClickable)
            assertFalse(pill.hasOnClickListeners())
            assertNull(pill.contentDescription)
            assertNull(
                "display-only status has no action pill",
                pillRow.findViewWithTag<TextView>(JitenWordDetail.ACTION_CHIP_TAG),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `attach renders no chip after rotation between status and frequency`() = runBlocking {
        configure()
        val gate = CompletableDeferred<Unit>()
        val frequencyEntered = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody(10, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(5))
        transport.respondDelayed(200, frequencyBody(42), gate) {
            frequencyEntered.complete(Unit)
        }
        val pillRow = themedPillRow()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            JitenWordDetail.attach(
                ctx = pillRow.context,
                scope = scope,
                badgeRow = pillRow,
                isAlive = { true },
                prefs = prefs,
                sourceLangId = SourceLangId.JA,
                identity = identity,
                repository = repo,
            )
            val job = scope.coroutineContext[Job]!!.children.single()
            withTimeout(5_000) { frequencyEntered.await() }
            repo.disconnect()
            gate.complete(Unit)
            awaitUntil("attach coroutine done after rotation") { job.isCompleted }
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.STATUS_CHIP_TAG))
            assertNull(pillRow.findViewWithTag<TextView>(JitenWordDetail.FREQUENCY_CHIP_TAG))
            assertFalse(pillRow.isVisible)
        } finally {
            scope.cancel()
        }
    }
}
