package com.playtranslate.jiten

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.TestSecretCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class JitenSaveTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val dir: File = Files.createTempDirectory("jiten-save").toFile()
    private val cacheFile = File(dir, "cache.json")
    private val transport = RecordingTransport()
    private lateinit var prefs: Prefs
    private lateinit var cache: JitenCache
    private lateinit var repo: JitenRepository
    private val identity = JitenWordIdentity(10, "食べる", "たべる", "食べる")

    @Before
    fun setUp() {
        sp().edit().clear().commit()
        prefs = Prefs(ctx, TestSecretCodec())
        assertTrue(prefs.replaceJitenAccount("ak_A", -1, ""))
        prefs.jitenDeckId = 9
        prefs.jitenDeckName = "Mining"
        prefs.jitenDeckIsActive = true
        cache = JitenCache(cacheFile)
        repo = JitenRepository(prefs, JitenClient(transport), cache)
    }

    @After
    fun tearDown() {
        sp().edit().clear().commit()
        dir.deleteRecursively()
    }

    private fun sp() = ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    private fun wordPosts() = transport.calls.filter {
        it.url.contains("/srs/study-decks/") && it.url.endsWith("/words")
    }

    private fun noDeckWordPost() = wordPosts().isEmpty()

    @Test
    fun `no deck returns no deck without transport calls`() = runBlocking {
        prefs.jitenDeckId = -1
        val session = repo.session()!!
        assertEquals(-1, session.deckId)
        val outcome = saveWordToJiten(repo, session, identity, "食べる。")
        assertEquals(JitenSaveOutcome.NoDeck, outcome)
        assertTrue(transport.calls.isEmpty())
    }

    @Test
    fun `empty resolve returns word not resolved`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, """{"resolved":[]}""")
        val outcome = saveWordToJiten(repo, session, identity, "食べる。")
        assertEquals(JitenSaveOutcome.WordNotResolved, outcome)
        assertEquals(1, transport.calls.size)
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `mismatched resolve word id or echoed pair returns word not resolved without add`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, jitenResolvedBody(wordId = 999))
        transport.respond(200, jitenResolvedBody(reading = "のむ"))
        assertEquals(
            JitenSaveOutcome.WordNotResolved,
            saveWordToJiten(repo, session, identity, null),
        )
        assertEquals(
            JitenSaveOutcome.WordNotResolved,
            saveWordToJiten(repo, session, identity, null),
        )
        assertEquals(2, transport.calls.size)
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `incomplete resolve returns word not resolved without caching or add`() = runBlocking {
        val session = repo.session()!!
        for (body in listOf(
            """{"resolved":[{"word":"食べる","reading":"たべる","wordId":10}]}""",
            """{"resolved":[{"word":"食べる","reading":"たべる","wordId":10,"readingIndex":null}]}""",
            """{"resolved":[{"word":"食べる","reading":"たべる","wordId":10,"readingIndex":256}]}""",
        )) {
            transport.respond(200, body)
            assertEquals(
                JitenSaveOutcome.WordNotResolved,
                saveWordToJiten(repo, session, identity, "食べる。"),
            )
            assertNull(cache.resolved(session.owner, JitenCache.resolveKey(identity)))
            assertTrue(noDeckWordPost())
        }
        assertEquals(3, transport.calls.size)
    }

    @Test
    fun `matched save reports sentence outcome and applies sentence length and target rules`() = runBlocking {
        val session = repo.session()!!
        data class Case(val sentence: String?, val addResponse: String, val expected: JitenSaveOutcome.Added)
        val cases = listOf(
            Case("食べる。", jitenAddBody(sentenceStored = true), JitenSaveOutcome.Added(true, false, false)),
            Case("あ".repeat(160) + "食べる", jitenAddBody(), JitenSaveOutcome.Added(null, true, false)),
            Case("今日は晴れ。", jitenAddBody(), JitenSaveOutcome.Added(null, true, false)),
            Case(
                "食べる。",
                jitenAddBody(sentenceStored = false, sentenceLimitReached = true),
                JitenSaveOutcome.Added(false, false, true),
            ),
        )
        for (case in cases) {
            cache.clear()
            val postsBefore = wordPosts().size
            transport.respond(200, jitenResolvedBody())
            transport.respond(200, jitenKeysBody())
            transport.respond(200, jitenActiveDeckBody())
            transport.respond(200, case.addResponse)
            val outcome = saveWordToJiten(repo, session, identity, case.sentence)
            assertEquals(case.expected, outcome)
            val add = transport.last
            assertTrue(add.url.endsWith("/srs/study-decks/9/words"))
            val body = add.body!!
            if (case.expected.sentenceSkipped) assertFalse("sentence must be omitted: $body", body.contains("sentence"))
            else assertTrue(body, body.contains("\"**食べる**。\""))
            assertEquals(postsBefore + 1, wordPosts().size)
        }
    }

    @Test
    fun `resolve failures return preflight failed without issuing a word post`() = runBlocking {
        val session = repo.session()!!
        for ((code, body) in listOf(
            500 to "{}",
            401 to """{"secret":"revoked"}""",
        )) {
            val callsBefore = transport.calls.size
            transport.respond(code, body)
            val outcome = saveWordToJiten(repo, session, identity, null)
            assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
            assertEquals(callsBefore + 1, transport.calls.size)
            assertTrue(noDeckWordPost())
        }
    }

    @Test
    fun `add rejections map to failed or deck missing`() = runBlocking {
        val session = repo.session()!!
        for ((code, body, expected) in listOf(
            Triple(200, jitenAddBody(success = false), JitenSaveOutcome.Failed),
            Triple(404, "{}", JitenSaveOutcome.DeckMissing),
            Triple(500, "{}", JitenSaveOutcome.Failed),
        )) {
            cache.clear()
            val postsBefore = wordPosts().size
            transport.respond(200, jitenResolvedBody())
            transport.respond(200, jitenKeysBody())
            transport.respond(200, jitenActiveDeckBody())
            transport.respond(code, body)
            val outcome = saveWordToJiten(repo, session, identity, "食べる。")
            assertEquals(expected, outcome)
            assertEquals(postsBefore + 1, wordPosts().size)
        }
    }

    @Test
    fun `word already in destination deck returns AlreadyInDeck even when inactive`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, jitenResolvedBody())
        transport.respond(200, jitenKeysBody(JitenKey(10, 0)))
        val outcome = saveWordToJiten(repo, session, identity, "食べる。")
        assertEquals(JitenSaveOutcome.AlreadyInDeck, outcome)
        assertEquals(2, transport.calls.size)
        assertTrue(transport.calls.none { it.url.endsWith("/srs/study-decks") })
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `word keys fetch failure returns preflight failed without word post`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, jitenResolvedBody())
        transport.respond(503, "{}")
        val outcome = saveWordToJiten(repo, session, identity, "食べる。")
        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(2, transport.calls.size)
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `deck study list failures or missing selection reject before word post`() = runBlocking {
        data class Case(val code: Int, val body: String, val expected: JitenSaveOutcome, val activeAfter: Boolean)
        for (case in listOf(
            Case(200, jitenInactiveDeckBody(9), JitenSaveOutcome.DeckMissing, false),
            Case(200, jitenActiveDeckBody(5, "Other"), JitenSaveOutcome.DeckMissing, false),
            Case(503, "{}", JitenSaveOutcome.PreflightFailed, true),
        )) {
            cache.clear()
            prefs.jitenDeckIsActive = true
            val session = repo.session()!!
            val callsBefore = transport.calls.size
            transport.respond(200, jitenResolvedBody())
            transport.respond(200, jitenKeysBody())
            transport.respond(case.code, case.body)
            val outcome = saveWordToJiten(repo, session, identity, "食べる。")
            assertEquals(case.expected, outcome)
            assertEquals(callsBefore + 3, transport.calls.size)
            assertTrue(transport.calls.last().url.endsWith("/srs/study-decks"))
            assertTrue(noDeckWordPost())
            assertEquals(case.activeAfter, prefs.jitenDeckIsActive)
        }
    }

    @Test
    fun `word keys 404 returns deck missing and invalidates current deck`() = runBlocking {
        val session = repo.session()!!
        val revBefore = repo.currentDeckRevision()
        transport.respond(200, jitenResolvedBody())
        transport.respond(404, "{}")
        val outcome = saveWordToJiten(repo, session, identity, "食べる。")
        assertEquals(JitenSaveOutcome.DeckMissing, outcome)
        assertEquals(2, transport.calls.size)
        assertTrue(noDeckWordPost())
        assertFalse(prefs.jitenDeckIsActive)
        assertTrue(repo.currentDeckRevision() > revBefore)
        assertEquals(repo.currentDeckRevision(), repo.deckChanges.value)
        assertFalse(repo.isDeckCurrent(session))
    }

    @Test
    fun `stale old session save does not clear new A binding or write`() = runBlocking {
        transport.respond(200, jitenValidateBody())
        repo.connect("ak_A").getOrThrow()
        val base = repo.session()!!
        assertTrue(repo.selectDeck(base, JitenStudyDeck(7, "A", 2)))
        val old = repo.session()!!
        assertTrue(repo.selectDeck(old, JitenStudyDeck(8, "B", 2)))
        assertTrue(repo.selectDeck(repo.session()!!, JitenStudyDeck(7, "A", 2)))
        val current = repo.session()!!
        val revBefore = repo.currentDeckRevision()
        val changesBefore = repo.deckChanges.value
        assertTrue(prefs.jitenDeckIsActive)
        cache.bindOwner(old.owner)
        cache.putResolved(old.owner, JitenCache.resolveKey(identity), JitenKey(10, 0))
        transport.respond(404, "{}")
        val callsBefore = transport.calls.size
        val outcome = saveWordToJiten(repo, old, identity, "食べる。")
        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(callsBefore, transport.calls.size)
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(7, prefs.jitenDeckId)
        assertEquals(revBefore, repo.currentDeckRevision())
        assertEquals(changesBefore, repo.deckChanges.value)
        assertTrue(repo.isDeckCurrent(current))
        assertEquals(0, wordPosts().size)
    }

    @Test
    fun `concurrent saves for same destination key serialize to one POST`() = runBlocking {
        val session = repo.session()!!
        val identity2 = JitenWordIdentity(10, "食べる", "たべる", "食べた")
        val firstGate = JitenGate()
        val secondDispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var first: Deferred<JitenSaveOutcome>? = null
        var second: Deferred<JitenSaveOutcome>? = null
        var failure: Throwable? = null
        try {
            transport.respond(200, jitenResolvedBody())
            transport.respond(200, jitenKeysBody())
            transport.respondDelayed(200, jitenActiveDeckBody(), firstGate)
            val firstJob = scope.async {
                saveWordToJiten(repo, session, identity, "食べる。")
            }
            first = firstJob
            withTimeout(5_000) { firstGate.entered.await() }
            val callsWhileFirstHeld = transport.calls.size

            // Step the second save on a manual dispatcher: it must return from
            // the cached resolution and suspend on the same destination save
            // gate while the first save is still held, issuing no transport call.
            val secondJob = scope.async(secondDispatcher) {
                saveWordToJiten(repo, session, identity2, "食べる。")
            }
            second = secondJob
            assertTrue(secondDispatcher.runNext())
            assertTrue(secondDispatcher.runNext())
            assertEquals(callsWhileFirstHeld, transport.calls.size)
            assertFalse(secondJob.isCompleted)
            assertFalse(secondDispatcher.hasPendingTask())

            transport.respond(200, jitenAddBody(sentenceStored = true))
            transport.respond(200, jitenKeysBody(JitenKey(10, 0)))
            firstGate.release()
            val firstOutcome = withTimeout(5_000) { firstJob.await() }
            while (!secondJob.isCompleted) assertTrue(secondDispatcher.runNext())
            val secondOutcome = withTimeout(5_000) { secondJob.await() }
            assertTrue("expected Added, got $firstOutcome", firstOutcome is JitenSaveOutcome.Added)
            assertEquals(JitenSaveOutcome.AlreadyInDeck, secondOutcome)
            assertEquals(1, wordPosts().size)
            val wordKeyCalls = transport.calls.withIndex().filter { it.value.url.endsWith("/word-keys") }
            assertEquals(2, wordKeyCalls.size)
            val addIndex = transport.calls.indexOfFirst { it.url.endsWith("/srs/study-decks/9/words") }
            assertTrue(wordKeyCalls.first().index < addIndex && addIndex < wordKeyCalls.last().index)
        } catch (t: Throwable) {
            failure = t
        }
        try {
            firstGate.release()
            scope.cancel()
            try {
                withTimeoutOrNull(5_000) {
                    while (first?.isCompleted == false || second?.isCompleted == false) {
                        secondDispatcher.runNext(1_000)
                    }
                }
            } finally {
                secondDispatcher.shutdownAndDrain()
            }
            if (first?.isCompleted == false || second?.isCompleted == false) {
                throw AssertionError(
                    "save race cleanup timed out: first=${first?.isCompleted}, " +
                        "second=${second?.isCompleted}, pending=${secondDispatcher.hasPendingTask()}",
                )
            }
        } catch (t: Throwable) {
            val current = failure
            if (current != null) current.addSuppressed(t) else failure = t
        }
        val error = failure
        if (error != null) throw error
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val lock = Any()
        private val tasks = ArrayDeque<Runnable>()
        private var waiter: CompletableDeferred<Unit>? = null
        private val forwarding = AtomicBoolean(false)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            var notify: CompletableDeferred<Unit>? = null
            val runNow = synchronized(lock) {
                if (forwarding.get()) {
                    true
                } else {
                    tasks.addLast(block)
                    notify = waiter
                    waiter = null
                    false
                }
            }
            if (runNow) block.run() else notify?.complete(Unit)
        }

        fun hasPendingTask(): Boolean = synchronized(lock) { tasks.isNotEmpty() }

        suspend fun runNext(timeoutMs: Long = 5_000): Boolean {
            while (true) {
                val task = synchronized(lock) {
                    if (forwarding.get()) return false
                    tasks.removeFirstOrNull()
                }
                if (task != null) {
                    task.run()
                    return true
                }
                val notify = CompletableDeferred<Unit>()
                val signal = synchronized(lock) {
                    if (forwarding.get()) return false
                    if (tasks.isNotEmpty()) null else {
                        waiter = notify
                        notify
                    }
                }
                if (signal == null) continue
                var woke = false
                try {
                    woke = withTimeoutOrNull(timeoutMs) { signal.await() } != null
                } finally {
                    if (!woke) synchronized(lock) { if (waiter === signal) waiter = null }
                }
                if (!woke) return false
            }
        }

        /** Drain queued work and forward all later dispatches so cleanup
         *  cannot strand a continuation returning after the test deadline. */
        fun shutdownAndDrain() {
            while (true) {
                val (signal, queued) = synchronized(lock) {
                    forwarding.set(true)
                    val pendingSignal = waiter
                    waiter = null
                    val pendingTasks = tasks.toList()
                    tasks.clear()
                    pendingSignal to pendingTasks
                }
                signal?.complete(Unit)
                if (queued.isEmpty()) return
                queued.forEach { it.run() }
            }
        }
    }

    @Test
    fun `concurrent saves for different keys do not block each other`() = runBlocking {
        val session = repo.session()!!
        val identity2 = JitenWordIdentity(11, "飲む", "のむ", "飲む")
        cache.bindOwner(session.owner)
        cache.putResolved(session.owner, JitenCache.resolveKey(identity), JitenKey(10, 0))
        cache.putResolved(session.owner, JitenCache.resolveKey(identity2), JitenKey(11, 0))
        val firstGate = JitenGate()
        transport.respond(200, jitenKeysBody())
        transport.respondDelayed(200, jitenActiveDeckBody(), firstGate)
        val first = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity, "食べる。")
        }
        withTimeout(5_000) { firstGate.entered.await() }

        transport.respond(200, jitenKeysBody())
        transport.respond(200, jitenActiveDeckBody())
        transport.respond(200, jitenAddBody(sentenceStored = true))
        val second = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity2, "飲む。")
        }
        val secondOutcome = withTimeout(5_000) { second.await() }
        assertTrue("expected Added, got $secondOutcome", secondOutcome is JitenSaveOutcome.Added)
        assertFalse("first key is still held behind its gate", first.isCompleted)
        transport.respond(200, jitenAddBody(sentenceStored = true))
        firstGate.release()
        val firstOutcome = withTimeout(5_000) { first.await() }
        assertTrue("expected Added, got $firstOutcome", firstOutcome is JitenSaveOutcome.Added)
        assertEquals(2, wordPosts().size)
    }

    @Test
    fun `rotation during gated resolve fails and issues no add`() = runBlocking {
        val session = repo.session()!!
        val gate = JitenGate()
        transport.respondDelayed(200, jitenResolvedBody(), gate)
        val job = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity, null)
        }
        withTimeout(5_000) { gate.entered.await() }
        assertEquals(1, transport.calls.size)
        repo.disconnect()
        gate.release()
        val outcome = withTimeout(5_000) { job.await() }
        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(1, transport.calls.size)
        assertTrue(noDeckWordPost())
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(identity)))
    }

    @Test
    fun `rotation during gated add fails without caching under the new account`() = runBlocking {
        val session = repo.session()!!
        val gate = JitenGate()
        transport.respond(200, jitenResolvedBody())
        transport.respond(200, jitenKeysBody())
        transport.respond(200, jitenActiveDeckBody())
        transport.respondDelayed(
            200,
            jitenAddBody(sentenceStored = true),
            gate,
        )
        transport.respond(200, jitenValidateBody())
        val job = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity, "食べる。")
        }
        withTimeout(5_000) { gate.entered.await() }
        assertEquals(4, transport.calls.size)
        repo.connect("ak_B").getOrThrow()
        val newSession = repo.session()!!
        gate.release()
        val outcome = withTimeout(5_000) { job.await() }
        assertTrue("expected Failed, got $outcome", outcome is JitenSaveOutcome.Failed)
        assertNull(cache.resolved(newSession.owner, JitenCache.resolveKey(identity)))
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(identity)))
    }
}
