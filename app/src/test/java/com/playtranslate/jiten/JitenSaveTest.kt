package com.playtranslate.jiten

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.TestSecretCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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

    private fun resolvedBody(
        wordId: Int = 10,
        word: String = "食べる",
        reading: String = "たべる",
        readingIndex: Int = 0,
    ): String =
        """{"resolved":[{"word":"$word","reading":"$reading","wordId":$wordId,"readingIndex":$readingIndex}]}"""

    private fun addBody(
        success: Boolean = true,
        sentenceStored: Boolean? = null,
        sentenceLimitReached: Boolean = false,
    ): String {
        val fields = mutableListOf("\"success\":$success")
        if (sentenceStored != null) fields += "\"sentenceStored\":$sentenceStored"
        if (sentenceLimitReached) fields += "\"sentenceLimitReached\":true"
        return "{${fields.joinToString(",")}}"
    }

    private fun noDeckWordPost() =
        transport.calls.none { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") }

    private fun activeDeckBody(deckId: Int = 9) =
        """[{"userStudyDeckId":$deckId,"name":"Mining","deckType":2,"isActive":true}]"""

    private fun wordKeysBody(vararg keys: JitenKey): String =
        keys.joinToString(",", "[", "]") {
            """{"wordId":${it.wordId},"readingIndex":${it.readingIndex}}"""
        }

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
        transport.respond(200, resolvedBody(wordId = 999))
        transport.respond(200, resolvedBody(reading = "のむ"))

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
    fun `matched save with stored sentence returns added and marks the sentence`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respond(200, addBody(success = true, sentenceStored = true))

        val outcome = saveWordToJiten(repo, session, identity, "食べる。")

        assertEquals(JitenSaveOutcome.Added(true, false, false), outcome)
        val add = transport.calls.last()
        assertTrue(add.url.endsWith("/srs/study-decks/9/words"))
        assertTrue(add.body!!.contains("\"**食べる**。\""))
        assertEquals(
            1,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
    }

    @Test
    fun `long sentence is skipped and omitted from the add body`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respond(200, addBody(success = true, sentenceStored = null))
        val longSentence = "あ".repeat(160) + "食べる"

        val outcome = saveWordToJiten(repo, session, identity, longSentence)

        assertEquals(JitenSaveOutcome.Added(null, true, false), outcome)
        val body = transport.calls.last().body!!
        assertTrue("sentence must be omitted: $body", !body.contains("sentence"))
    }

    @Test
    fun `short sentence without target is skipped and omitted from the add body`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respond(200, addBody(success = true, sentenceStored = null))

        val outcome = saveWordToJiten(repo, session, identity, "今日は晴れ。")

        assertEquals(JitenSaveOutcome.Added(null, true, false), outcome)
        val body = transport.calls.last().body!!
        assertTrue("sentence must be omitted: $body", !body.contains("sentence"))
    }

    @Test
    fun `resolve 500 returns preflight failed without issuing a word post`() = runBlocking {
        val session = repo.session()!!
        transport.respond(500, """{}""")

        val outcome = saveWordToJiten(repo, session, identity, null)

        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(1, transport.calls.size)
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `resolve 401 returns preflight failed without issuing a word post`() = runBlocking {
        val session = repo.session()!!
        transport.respond(401, """{"secret":"revoked"}""")

        val outcome = saveWordToJiten(repo, session, identity, null)

        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(1, transport.calls.size)
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `add success false returns failed rejection`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respond(200, addBody(success = false))

        val outcome = saveWordToJiten(repo, session, identity, "食べる。")

        assertEquals(JitenSaveOutcome.Failed, outcome)
    }

    @Test
    fun `sentence limit reached returns added false false true`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respond(
            200,
            addBody(success = true, sentenceStored = false, sentenceLimitReached = true),
        )

        val outcome = saveWordToJiten(repo, session, identity, "食べる。")

        assertEquals(JitenSaveOutcome.Added(false, false, true), outcome)
        assertTrue(transport.calls.last().body!!.contains("\"**食べる**。\""))
    }

    @Test
    fun `add 404 returns deck missing`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respond(404, """{}""")

        val outcome = saveWordToJiten(repo, session, identity, null)

        assertEquals(JitenSaveOutcome.DeckMissing, outcome)
    }

    @Test
    fun `add 500 returns failed`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respond(500, """{}""")

        val outcome = saveWordToJiten(repo, session, identity, null)

        assertEquals(JitenSaveOutcome.Failed, outcome)
    }

    @Test
    fun `word already in destination deck returns AlreadyInDeck even when inactive`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody(JitenKey(10, 0)))

        val outcome = saveWordToJiten(repo, session, identity, "食べる。")

        assertEquals(JitenSaveOutcome.AlreadyInDeck, outcome)
        assertEquals(2, transport.calls.size)
        assertTrue(transport.calls.none { it.url.endsWith("/srs/study-decks") })
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `word keys fetch failure returns preflight failed without word post`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(503, """{}""")

        val outcome = saveWordToJiten(repo, session, identity, "食べる。")

        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(2, transport.calls.size)
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `inactive selected deck fails save before word post and refreshes flag`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(
            200,
            """[{"userStudyDeckId":9,"name":"Mining","deckType":2,"isActive":false}]""",
        )

        val outcome = saveWordToJiten(repo, session, identity, "食べる。")

        assertEquals(JitenSaveOutcome.DeckMissing, outcome)
        assertEquals(3, transport.calls.size)
        assertTrue(transport.calls.last().url.endsWith("/srs/study-decks"))
        assertTrue(noDeckWordPost())
        assertEquals(false, prefs.jitenDeckIsActive)
    }

    @Test
    fun `missing selected deck fails save before word post`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(
            200,
            """[{"userStudyDeckId":5,"name":"Other","deckType":2,"isActive":true}]""",
        )

        val outcome = saveWordToJiten(repo, session, identity, "食べる。")

        assertEquals(JitenSaveOutcome.DeckMissing, outcome)
        assertEquals(3, transport.calls.size)
        assertTrue(noDeckWordPost())
        assertEquals(false, prefs.jitenDeckIsActive)
    }

    @Test
    fun `study decks fetch failure returns preflight failed without word post`() = runBlocking {
        val session = repo.session()!!
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(503, """{}""")

        val outcome = saveWordToJiten(repo, session, identity, "食べる。")

        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(3, transport.calls.size)
        assertTrue(noDeckWordPost())
    }

    @Test
    fun `word keys 404 returns deck missing and invalidates current deck`() = runBlocking {
        val session = repo.session()!!
        val revBefore = repo.currentDeckRevision()
        transport.respond(200, resolvedBody())
        transport.respond(404, """{}""")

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
        transport.respond(200, """{"mastered":0}""")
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
        transport.respond(404, """{}""")
        val callsBefore = transport.calls.size

        val outcome = saveWordToJiten(repo, old, identity, "食べる。")

        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(callsBefore, transport.calls.size)
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(7, prefs.jitenDeckId)
        assertEquals(revBefore, repo.currentDeckRevision())
        assertEquals(changesBefore, repo.deckChanges.value)
        assertTrue(repo.isDeckCurrent(current))
        assertEquals(0, transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") })
    }

    @Test
    fun `concurrent saves for same destination key serialize to one POST`() = runBlocking {
        val session = repo.session()!!
        cache.bindOwner(session.owner)
        cache.putResolved(session.owner, JitenCache.resolveKey(identity), JitenKey(10, 0))
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, wordKeysBody())
        transport.respondDelayed(200, activeDeckBody(), gate) { entered.complete(Unit) }

        val first = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity, "食べる。")
        }
        withTimeout(5_000) { entered.await() }
        val callsWhileHeld = transport.calls.size
        val second = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity, "食べる。")
        }
        repeat(20) {
            Thread.sleep(5)
        }
        assertEquals("second save waits before word-keys", callsWhileHeld, transport.calls.size)
        assertFalse(second.isCompleted)

        transport.respond(200, addBody(success = true, sentenceStored = true))
        transport.respond(200, wordKeysBody(JitenKey(10, 0)))
        gate.complete(Unit)
        val firstOutcome = withTimeout(5_000) { first.await() }
        val secondOutcome = withTimeout(5_000) { second.await() }

        assertTrue("expected Added, got $firstOutcome", firstOutcome is JitenSaveOutcome.Added)
        assertEquals(JitenSaveOutcome.AlreadyInDeck, secondOutcome)
        assertEquals(
            1,
            transport.calls.count { it.url.endsWith("/srs/study-decks/9/words") },
        )
        assertEquals(2, transport.calls.count { it.url.endsWith("/word-keys") })
    }

    @Test
    fun `concurrent saves for different keys do not block each other`() = runBlocking {
        val session = repo.session()!!
        val identity2 = JitenWordIdentity(11, "飲む", "のむ", "飲む")
        cache.bindOwner(session.owner)
        cache.putResolved(session.owner, JitenCache.resolveKey(identity), JitenKey(10, 0))
        cache.putResolved(session.owner, JitenCache.resolveKey(identity2), JitenKey(11, 0))
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, wordKeysBody())
        transport.respondDelayed(200, activeDeckBody(), gate) { entered.complete(Unit) }

        val first = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity, "食べる。")
        }
        withTimeout(5_000) { entered.await() }

        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respond(200, addBody(success = true, sentenceStored = true))
        val second = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity2, "飲む。")
        }
        val secondOutcome = withTimeout(5_000) { second.await() }
        assertTrue("expected Added, got $secondOutcome", secondOutcome is JitenSaveOutcome.Added)
        assertFalse("first key is still held behind its gate", first.isCompleted)

        transport.respond(200, addBody(success = true, sentenceStored = true))
        gate.complete(Unit)
        val firstOutcome = withTimeout(5_000) { first.await() }
        assertTrue("expected Added, got $firstOutcome", firstOutcome is JitenSaveOutcome.Added)
        assertEquals(
            2,
            transport.calls.count { it.url.contains("/srs/study-decks/") && it.url.endsWith("/words") },
        )
    }

    @Test
    fun `rotation during gated resolve fails and issues no add`() = runBlocking {
        val session = repo.session()!!
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respondDelayed(200, resolvedBody(), gate) { entered.complete(Unit) }

        val job = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity, null)
        }
        withTimeout(5_000) { entered.await() }
        assertEquals(1, transport.calls.size)
        repo.disconnect()
        gate.complete(Unit)

        val outcome = withTimeout(5_000) { job.await() }
        assertEquals(JitenSaveOutcome.PreflightFailed, outcome)
        assertEquals(1, transport.calls.size)
        assertTrue(noDeckWordPost())
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(identity)))
    }

    @Test
    fun `rotation during gated add fails without caching under the new account`() = runBlocking {
        val session = repo.session()!!
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody())
        transport.respond(200, wordKeysBody())
        transport.respond(200, activeDeckBody())
        transport.respondDelayed(
            200,
            addBody(success = true, sentenceStored = true),
            gate,
        ) { entered.complete(Unit) }
        transport.respond(200, """{"mastered":0}""")

        val job = async(Dispatchers.Default) {
            saveWordToJiten(repo, session, identity, "食べる。")
        }
        withTimeout(5_000) { entered.await() }
        assertEquals(4, transport.calls.size)

        repo.connect("ak_B").getOrThrow()
        val newSession = repo.session()!!
        gate.complete(Unit)

        val outcome = withTimeout(5_000) { job.await() }
        assertTrue("expected Failed, got $outcome", outcome is JitenSaveOutcome.Failed)
        assertNull(cache.resolved(newSession.owner, JitenCache.resolveKey(identity)))
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(identity)))
    }
}
