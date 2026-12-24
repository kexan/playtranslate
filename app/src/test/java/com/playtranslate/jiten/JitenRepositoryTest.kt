package com.playtranslate.jiten

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.TestSecretCodec
import com.playtranslate.security.SecretCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class JitenRepositoryTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val dir: File = Files.createTempDirectory("jiten-repo").toFile()
    private val cacheFile = File(dir, "cache.json")
    private val transport = RecordingTransport()
    private var now = 1000L
    private lateinit var prefs: Prefs
    private lateinit var cache: JitenCache
    private lateinit var repo: JitenRepository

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

    private fun resolvedBody(wordId: Int, word: String, reading: String, readingIndex: Int): String =
        """{"resolved":[{"word":"$word","reading":"$reading","wordId":$wordId,"readingIndex":$readingIndex}]}"""

    private fun lookupBody(vararg states: Int, decks: List<Int> = emptyList()): String =
        jitenLookupBody(states.toList(), decks)

    private fun trackedBody(vararg keys: JitenKey): String =
        keys.joinToString(",", "[", "]") { """{"wordId":${it.wordId},"readingIndex":${it.readingIndex}}""" }

    private fun resolvedRow(
        wordId: Int,
        word: String,
        reading: String,
        readingIndex: Int?,
    ): String {
        val index = if (readingIndex == null) "" else ",\"readingIndex\":$readingIndex"
        return "{\"word\":\"$word\",\"reading\":\"$reading\",\"wordId\":$wordId$index}"
    }

    private fun resolvedRowsBody(vararg rows: String): String =
        """{"resolved":[${rows.joinToString(",")}]}"""

    private fun lookupBatchBody(vararg rows: List<Int>): String =
        jitenLookupBatchBody(rows.toList())

    /** A gate that signals when the transport's delayed response starts
     *  awaiting it, i.e. after the call has been recorded and is in flight. */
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

    @Test
    fun `connect validates before saving and detects failed persistence`() = runBlocking {
        // Revoked key: validation fails, nothing saved.
        transport.respond(401, """{"secret":"do-not-copy"}""")
        assertTrue(repo.connect("ak_bad").isFailure)
        assertEquals("", prefs.jitenApiKey)
        assertNull(repo.session())
        assertFalse(repo.isConfigured)

        // Valid validate but persistence fails (broken keystore): failure and
        // neither deck prefs nor cache are touched.
        val brokenPrefs = Prefs(ctx, TestSecretCodec(encryptWorks = false))
        brokenPrefs.jitenDeckId = 7
        brokenPrefs.jitenDeckName = "Mining"
        brokenPrefs.jitenDeckIsActive = true
        val brokenCache = JitenCache(File(dir, "broken.json"))
        val seedOwner = "seed"
        brokenCache.bindOwner(seedOwner)
        brokenCache.replaceTracked(seedOwner, listOf(JitenKey(1, 0)), 5)
        val brokenTransport = RecordingTransport()
        brokenTransport.respond(200, """{"mastered":0}""")
        val brokenRepo = JitenRepository(brokenPrefs, JitenClient(brokenTransport), brokenCache, clock = { now })

        val persistFailed = brokenRepo.connect("ak_candidate")
        assertTrue(persistFailed.exceptionOrNull() is JitenStorageException)
        assertEquals("", brokenPrefs.jitenApiKey)
        assertNull(brokenRepo.session())
        assertEquals(7, brokenPrefs.jitenDeckId)
        assertEquals("Mining", brokenPrefs.jitenDeckName)
        assertTrue(brokenCache.isTracked(seedOwner, JitenKey(1, 0)))
        assertFalse(brokenTransport.calls.isEmpty())

        // Valid validate and writable prefs: success.
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_candidate").getOrThrow()
        assertEquals("ak_candidate", prefs.jitenApiKey)
        assertNotNull(repo.session())
        assertTrue(repo.isConfigured)
    }

    @Test
    fun `connect failed candidate verification preserves the existing account and secret`() = runBlocking {
        val goodPrefs = Prefs(ctx, TestSecretCodec())
        assertTrue(goodPrefs.replaceJitenAccount("ak_old", -1, ""))
        goodPrefs.jitenDeckId = 9
        goodPrefs.jitenDeckName = "Mining"
        goodPrefs.jitenDeckIsActive = true
        val oldStored = sp().getString("jiten_api_key", null)
        assertEquals(TestSecretCodec.enc("jiten_api_key", "ak_old"), oldStored)

        val ownerOld = jitenAccountOwner("ak_old")
        val seedCache = JitenCache(cacheFile)
        seedCache.bindOwner(ownerOld)
        seedCache.replaceTracked(ownerOld, listOf(JitenKey(5, 0)), 77)

        // Old ciphertext decrypts, but the candidate cannot be verified.
        val codec = object : SecretCodec {
            private val delegate = TestSecretCodec()
            override fun encrypt(context: String, plaintext: String): String? =
                delegate.encrypt(context, plaintext)
            override fun decrypt(context: String, stored: String): String? =
                if (stored == TestSecretCodec.enc(context, "ak_bad")) null
                else delegate.decrypt(context, stored)
        }
        val badPrefs = Prefs(ctx, codec)
        val badTransport = RecordingTransport()
        badTransport.respond(200, """{"mastered":0}""")
        val badRepo = JitenRepository(
            badPrefs,
            JitenClient(badTransport),
            JitenCache(cacheFile),
            clock = { now },
        )

        val result = badRepo.connect("ak_bad")
        assertTrue(result.exceptionOrNull() is JitenStorageException)
        assertEquals(oldStored, sp().getString("jiten_api_key", null))
        assertEquals("ak_old", goodPrefs.jitenApiKey)
        assertEquals("ak_old", badRepo.session()!!.apiKey)
        assertEquals(9, badPrefs.jitenDeckId)
        assertEquals("Mining", badPrefs.jitenDeckName)
        assertTrue(badPrefs.jitenDeckIsActive)
        assertTrue(JitenCache(cacheFile).isTracked(ownerOld, JitenKey(5, 0)))
        assertEquals(77L, JitenCache(cacheFile).lastSyncAt(ownerOld))
    }

    @Test
    fun `successful key replacement clears previous account data and failed replacement keeps it`() = runBlocking {
        val deck = JitenStudyDeck(9, "Mining", 2)

        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(JitenKey(5, 0)))
        repo.connect("ak_old").getOrThrow()
        val oldSession = repo.session()!!
        val oldOwner = oldSession.owner
        assertTrue(repo.selectDeck(oldSession, deck))
        repo.syncKnown(oldSession).getOrThrow()
        assertTrue(cache.isTracked(oldOwner, JitenKey(5, 0)))

        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_new").getOrThrow()
        assertEquals("ak_new", prefs.jitenApiKey)
        assertEquals(-1, prefs.jitenDeckId)
        assertEquals("", prefs.jitenDeckName)
        assertFalse(cache.hasSynced(oldOwner))
        assertFalse(cache.isTracked(oldOwner, JitenKey(5, 0)))
        assertFalse(repo.isAccountCurrent(oldSession))
        assertEquals(jitenAccountOwner("ak_new"), repo.session()!!.owner)

        // Set the old account back up, then fail replacement validation.
        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(JitenKey(5, 0)))
        repo.connect("ak_old").getOrThrow()
        val keptSession = repo.session()!!
        assertTrue(repo.selectDeck(keptSession, deck))
        repo.syncKnown(keptSession).getOrThrow()

        transport.respond(401, """{}""")
        assertTrue(repo.connect("ak_bad").isFailure)
        assertEquals("ak_old", prefs.jitenApiKey)
        assertEquals(9, prefs.jitenDeckId)
        assertEquals("Mining", prefs.jitenDeckName)
        assertTrue(cache.hasSynced(oldOwner))
        assertTrue(cache.isTracked(oldOwner, JitenKey(5, 0)))
        assertTrue(repo.isAccountCurrent(keptSession))
        assertEquals(1, repo.syncStats(keptSession)!!.trackedCount)
    }

    @Test
    fun `pending connect does not resurrect an account after disconnect`() = runBlocking {
        val base = CompletableDeferred<Unit>()
        val gate = SignalingGate(base)
        transport.respondDelayed(200, """{"mastered":0}""", gate)

        val job = async(Dispatchers.Default) { repo.connect("ak_new") }
        withTimeout(5_000) { gate.awaited.await() }
        assertFalse(transport.calls.isEmpty())

        repo.disconnect()
        base.complete(Unit)

        val result = withTimeout(5_000) { job.await() }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is JitenAccountChangedException)
        assertEquals("", prefs.jitenApiKey)
        assertNull(repo.session())
    }

    @Test
    fun `disconnect clears key deck cache and invalidates sessions`() = runBlocking {
        val deck = JitenStudyDeck(9, "Mining", 2)
        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(JitenKey(5, 0)))
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        assertTrue(repo.selectDeck(session, deck))
        repo.syncKnown(session).getOrThrow()
        assertTrue(cache.hasSynced(session.owner))

        repo.disconnect()

        assertEquals("", prefs.jitenApiKey)
        assertEquals(-1, prefs.jitenDeckId)
        assertEquals("", prefs.jitenDeckName)
        assertNull(repo.session())
        assertFalse(repo.isConfigured)
        assertFalse(repo.isAccountCurrent(session))
        assertFalse(cache.hasSynced(session.owner))
        assertNull(repo.syncStats(session))
        assertFalse(repo.selectDeck(session, deck))
        assertEquals(-1, prefs.jitenDeckId)
        assertEquals("", prefs.jitenDeckName)
    }

    @Test
    fun `syncKnown stores tracked keys for the session and dedupes concurrent calls`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!

        val base = CompletableDeferred<Unit>()
        val gate = SignalingGate(base)
        transport.respondDelayed(200, trackedBody(JitenKey(1, 0), JitenKey(2, 1)), gate)

        val first = async(Dispatchers.Default) { repo.syncKnown(session) }
        withTimeout(5_000) { gate.awaited.await() }

        val second = repo.syncKnown(session)
        assertTrue(second.exceptionOrNull() is JitenBusyException)

        base.complete(Unit)
        val result = withTimeout(5_000) { first.await() }
        assertEquals(2, result.getOrThrow())
        assertTrue(cache.isTracked(session.owner, JitenKey(1, 0)))
        assertTrue(cache.isTracked(session.owner, JitenKey(2, 1)))
        val stats = repo.syncStats(session)!!
        assertEquals(2, stats.trackedCount)
        assertEquals(now, stats.lastSyncAt)
    }

    @Test
    fun `disconnect during gated sync fails with account changed and leaves cache unset`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!

        val base = CompletableDeferred<Unit>()
        val gate = SignalingGate(base)
        transport.respondDelayed(200, trackedBody(JitenKey(1, 0)), gate)

        val job = async(Dispatchers.Default) { repo.syncKnown(session) }
        withTimeout(5_000) { gate.awaited.await() }

        repo.disconnect()
        base.complete(Unit)

        val result = withTimeout(5_000) { job.await() }
        assertTrue(result.exceptionOrNull() is JitenAccountChangedException)
        assertFalse(cache.hasSynced(session.owner))
        assertNull(repo.syncStats(session))
        assertFalse(JitenCache(cacheFile).hasSynced(session.owner))
    }

    @Test
    fun `deck selection validates the session under the lock`() = runBlocking {
        val deck = JitenStudyDeck(7, "Mining", 2)
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()

        // Stale session after disconnect is rejected without touching prefs.
        val stale = repo.session()!!
        repo.disconnect()
        assertFalse(repo.selectDeck(stale, deck))
        assertEquals(-1, prefs.jitenDeckId)
        assertEquals("", prefs.jitenDeckName)

        // Current session selects the deck.
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val oldDeckSession = repo.session()!!
        assertTrue(repo.selectDeck(oldDeckSession, deck))
        assertEquals(7, prefs.jitenDeckId)
        assertEquals("Mining", prefs.jitenDeckName)
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(7, repo.session()!!.deckId)

        // A session saved with the previous deck id fails add before any POST.
        val callsBefore = transport.calls.size
        val add = repo.addToDeck(oldDeckSession, JitenKey(1, 0), null)
        assertTrue(add.exceptionOrNull() is JitenAccountChangedException)
        assertEquals(callsBefore, transport.calls.size)
        // Chip/account sessions with the old deck id remain account-current.
        assertTrue(repo.isAccountCurrent(oldDeckSession))
        assertEquals(7, prefs.jitenDeckId)
    }

    @Test
    fun `selectDeck rejects inactive and non-static decks`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!

        assertFalse(repo.selectDeck(session, JitenStudyDeck(8, "Paused", 2, isActive = false)))
        assertFalse(repo.selectDeck(session, JitenStudyDeck(9, "Dynamic", 3, isActive = true)))
        assertEquals(-1, prefs.jitenDeckId)
        assertEquals("", prefs.jitenDeckName)
        assertFalse(prefs.jitenDeckIsActive)
        assertEquals(-1, repo.session()!!.deckId)
    }

    @Test
    fun `deckContainsWord fetches live keys and rejects stale binding`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val base = repo.session()!!
        assertTrue(repo.selectDeck(base, JitenStudyDeck(7, "Mining", 2)))
        val session = repo.session()!!
        val key = JitenKey(10, 2)

        prefs.jitenDeckIsActive = false
        transport.respond(
            200,
            """[{"wordId":10,"readingIndex":2},{"wordId":11,"readingIndex":0}]""",
        )
        assertEquals(true, repo.deckContainsWord(session, key).getOrThrow())
        assertTrue(transport.last.url.endsWith("/srs/study-decks/7/word-keys"))
        prefs.jitenDeckIsActive = true
        transport.respond(200, """[{"wordId":11,"readingIndex":0}]""")
        assertEquals(false, repo.deckContainsWord(session, key).getOrThrow())

        val callsBefore = transport.calls.size
        assertTrue(repo.selectDeck(session, JitenStudyDeck(8, "Other", 2)))
        val stale = repo.deckContainsWord(session, key)
        assertTrue(stale.exceptionOrNull() is JitenAccountChangedException)
        assertEquals(callsBefore, transport.calls.size)
    }

    @Test
    fun `invalidateDeckIfCurrent only clears the matching current deck`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val base = repo.session()!!
        assertTrue(repo.selectDeck(base, JitenStudyDeck(7, "Mining", 2)))
        val session7 = repo.session()!!
        val rev7 = repo.currentDeckRevision()

        assertFalse(repo.invalidateDeckIfCurrent(session7, 8))
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(rev7, repo.currentDeckRevision())

        assertTrue(repo.selectDeck(session7, JitenStudyDeck(8, "Other", 2)))
        val session8 = repo.session()!!
        val rev8 = repo.currentDeckRevision()
        assertFalse(repo.invalidateDeckIfCurrent(session7, 7))
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(8, prefs.jitenDeckId)
        assertEquals(rev8, repo.currentDeckRevision())

        assertTrue(repo.invalidateDeckIfCurrent(session8, 8))
        assertFalse(prefs.jitenDeckIsActive)
        assertTrue(repo.currentDeckRevision() > rev8)
        assertFalse(repo.isDeckCurrent(session8))
        assertEquals(repo.currentDeckRevision(), repo.deckChanges.value)

        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_B").getOrThrow()
        val sessionB = repo.session()!!
        assertTrue(repo.selectDeck(sessionB, JitenStudyDeck(9, "Third", 2)))
        val revB = repo.currentDeckRevision()
        assertFalse(repo.invalidateDeckIfCurrent(session8, 8))
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(9, prefs.jitenDeckId)
        assertEquals(revB, repo.currentDeckRevision())
    }

    @Test
    fun `invalidateDeckIfCurrent ignores stale A to B to A binding`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val base = repo.session()!!
        assertTrue(repo.selectDeck(base, JitenStudyDeck(7, "A", 2)))
        val a1 = repo.session()!!
        assertTrue(repo.selectDeck(a1, JitenStudyDeck(8, "B", 2)))
        assertTrue(repo.selectDeck(repo.session()!!, JitenStudyDeck(7, "A", 2)))
        val a2 = repo.session()!!
        val revA2 = repo.currentDeckRevision()
        val changesA2 = repo.deckChanges.value
        assertTrue(prefs.jitenDeckIsActive)

        assertFalse(repo.invalidateDeckIfCurrent(a1, 7))
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(7, prefs.jitenDeckId)
        assertEquals(revA2, repo.currentDeckRevision())
        assertEquals(changesA2, repo.deckChanges.value)
        assertTrue(repo.isDeckCurrent(a2))
    }

    @Test
    fun `stale studyDecks response does not overwrite newer A to B to A binding`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val base = repo.session()!!
        assertTrue(repo.selectDeck(base, JitenStudyDeck(7, "A", 2)))
        val a1 = repo.session()!!
        val gateBase = CompletableDeferred<Unit>()
        val gate = SignalingGate(gateBase)
        transport.respondDelayed(
            200,
            """[{"userStudyDeckId":7,"name":"A","deckType":2,"isActive":false}]""",
            gate,
        )
        val job = async(Dispatchers.Default) { repo.studyDecks(a1) }
        withTimeout(5_000) { gate.awaited.await() }

        assertTrue(repo.selectDeck(a1, JitenStudyDeck(8, "B", 2)))
        assertTrue(repo.selectDeck(repo.session()!!, JitenStudyDeck(7, "A", 2)))
        val a2 = repo.session()!!
        val revA2 = repo.currentDeckRevision()
        val changesA2 = repo.deckChanges.value
        assertTrue(prefs.jitenDeckIsActive)

        gateBase.complete(Unit)
        val staleResult = withTimeout(5_000) { job.await() }
        assertTrue(staleResult.isSuccess)
        assertTrue("stale response must not clear the newer binding", prefs.jitenDeckIsActive)
        assertEquals(7, prefs.jitenDeckId)
        assertEquals(revA2, repo.currentDeckRevision())
        assertEquals(changesA2, repo.deckChanges.value)

        // The current binding's response still refreshes normally.
        transport.respond(
            200,
            """[{"userStudyDeckId":7,"name":"A","deckType":2,"isActive":false}]""",
        )
        assertTrue(repo.studyDecks(a2).isSuccess)
        assertFalse(prefs.jitenDeckIsActive)
        assertTrue(repo.currentDeckRevision() > revA2)
        assertFalse(repo.isDeckCurrent(a2))
    }

    @Test
    fun `studyDecks refreshes selected active state and addToDeck refuses inactive destination`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val base = repo.session()!!
        assertTrue(repo.selectDeck(base, JitenStudyDeck(7, "Mining", 2)))
        val session = repo.session()!!
        assertTrue(prefs.jitenDeckIsActive)
        assertTrue(repo.isDeckCurrent(session))

        transport.respond(
            200,
            """[{"userStudyDeckId":7,"name":"Mining","deckType":2,"isActive":false}]""",
        )
        val decks = repo.studyDecks(session).getOrThrow()
        assertFalse(decks.single().isActive)
        assertFalse(prefs.jitenDeckIsActive)
        assertFalse(repo.isDeckCurrent(session))

        val callsBefore = transport.calls.size
        val add = repo.addToDeck(session, JitenKey(1, 0), null)
        assertTrue(add.exceptionOrNull() is JitenAccountChangedException)
        assertEquals(callsBefore, transport.calls.size)
    }

    @Test
    fun `addToDeck failed response after deck change keeps server failure and account change reports account changed`() = runBlocking {
        val deck = JitenStudyDeck(7, "Mining", 2)
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val baseSession = repo.session()!!
        assertTrue(repo.selectDeck(baseSession, deck))
        val session = repo.session()!!

        // Deck changes while a failing add is in flight: the accepted dispatch
        // keeps the server's failure instead of inventing an account change.
        val deckBase = CompletableDeferred<Unit>()
        val deckGate = SignalingGate(deckBase)
        transport.respondDelayed(503, """{}""", deckGate)
        val deckJob = async(Dispatchers.Default) { repo.addToDeck(session, JitenKey(1, 0), null) }
        withTimeout(5_000) { deckGate.awaited.await() }
        assertTrue(repo.selectDeck(session, JitenStudyDeck(8, "Other", 2)))
        deckBase.complete(Unit)
        val deckResult = withTimeout(5_000) { deckJob.await() }
        val deckError = deckResult.exceptionOrNull()
        assertTrue("expected server failure, got $deckError", deckError is JitenApiException)
        assertEquals(503, (deckError as JitenApiException).statusCode)

        // Account rotates while a failing add is in flight.
        val sessionAfterDeck = repo.session()!!
        val accountBase = CompletableDeferred<Unit>()
        val accountGate = SignalingGate(accountBase)
        transport.respondDelayed(503, """{}""", accountGate)
        transport.respond(200, """{"mastered":0}""")
        val accountJob = async(Dispatchers.Default) {
            repo.addToDeck(sessionAfterDeck, JitenKey(1, 0), null)
        }
        withTimeout(5_000) { accountGate.awaited.await() }
        repo.connect("ak_B").getOrThrow()
        accountBase.complete(Unit)
        val accountResult = withTimeout(5_000) { accountJob.await() }
        assertTrue(accountResult.exceptionOrNull() is JitenAccountChangedException)
    }

    @Test
    fun `addToDeck accepted response survives same-account deck switch during flight`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val base = repo.session()!!
        assertTrue(repo.selectDeck(base, JitenStudyDeck(7, "Mining", 2)))
        val session = repo.session()!!

        val baseGate = CompletableDeferred<Unit>()
        val gate = SignalingGate(baseGate)
        transport.respondDelayed(200, """{"success":true,"sentenceStored":true}""", gate)
        val job = async(Dispatchers.Default) { repo.addToDeck(session, JitenKey(1, 0), null) }
        withTimeout(5_000) { gate.awaited.await() }
        assertTrue(repo.selectDeck(session, JitenStudyDeck(8, "Other", 2)))
        baseGate.complete(Unit)

        val result = withTimeout(5_000) { job.await() }
        val response = result.getOrThrow()
        assertTrue(response.success)
        assertEquals(true, response.sentenceStored)
        assertEquals(1, transport.calls.count { it.url.endsWith("/srs/study-decks/7/words") })
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks/8/words") })
    }

    @Test
    fun `resolve validates echoed pair and pack id then caches`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!

        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        transport.respond(200, resolvedBody(123, "食べる", "たべる", 1))
        val key = repo.resolve(session, identity)
        assertEquals(JitenKey(123, 1), key)

        val callsAfterFirst = transport.calls.size
        assertEquals(key, repo.resolve(session, identity))
        assertEquals(callsAfterFirst, transport.calls.size)

        // Echoed pack id mismatch -> null, not cached.
        val wrongId = JitenWordIdentity(200, "飲む", "のむ", "飲む")
        transport.respond(200, resolvedBody(999, "飲む", "のむ", 0))
        assertNull(repo.resolve(session, wrongId))
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(wrongId)))

        // Echoed word mismatch -> null, not cached.
        val wrongWord = JitenWordIdentity(300, "書く", "かく", "書く")
        transport.respond(200, resolvedBody(300, "読む", "かく", 0))
        assertNull(repo.resolve(session, wrongWord))
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(wrongWord)))

        // Echoed reading mismatch -> null, not cached.
        val wrongReading = JitenWordIdentity(400, "行く", "いく", "行く")
        transport.respond(200, resolvedBody(400, "行く", "ゆく", 0))
        assertNull(repo.resolve(session, wrongReading))
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(wrongReading)))

        // Missing reading is compared against the echoed empty reading.
        val noReading = JitenWordIdentity(500, "猫", null, "猫")
        transport.respond(200, resolvedBody(500, "猫", "", 2))
        assertEquals(JitenKey(500, 2), repo.resolve(session, noReading))
    }

    @Test
    fun `resolve requires an explicit reading index in range and caches nothing otherwise`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        val cacheKey = JitenCache.resolveKey(identity)

        val invalidBodies = listOf(
            """{"resolved":[{"word":"食べる","reading":"たべる","wordId":123}]}""",
            """{"resolved":[{"word":"食べる","reading":"たべる","wordId":123,"readingIndex":null}]}""",
            """{"resolved":[{"word":"食べる","reading":"たべる","wordId":123,"readingIndex":-1}]}""",
            """{"resolved":[{"word":"食べる","reading":"たべる","wordId":123,"readingIndex":256}]}""",
        )
        for (body in invalidBodies) {
            transport.respond(200, body)
            assertNull("expected no key for $body", repo.resolve(session, identity))
            assertNull(cache.resolved(session.owner, cacheKey))
        }

        // Explicit boundary indexes are accepted and cached.
        val callsBefore = transport.calls.size
        transport.respond(200, resolvedBody(123, "食べる", "たべる", 255))
        assertEquals(JitenKey(123, 255), repo.resolve(session, identity))
        assertEquals(JitenKey(123, 255), cache.resolved(session.owner, cacheKey))
        assertEquals(callsBefore + 1, transport.calls.size)
    }

    @Test
    fun `resolve rotation while response is gated throws account changed and caches nothing`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val sessionA = repo.session()!!
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")

        val base = CompletableDeferred<Unit>()
        val gate = SignalingGate(base)
        transport.respondDelayed(200, resolvedBody(123, "食べる", "たべる", 1), gate)
        transport.respond(200, """{"mastered":0}""")

        val job = async(Dispatchers.Default) {
            runCatching { repo.resolve(sessionA, identity) }
        }
        withTimeout(5_000) { gate.awaited.await() }

        repo.connect("ak_B").getOrThrow()
        base.complete(Unit)

        val thrown = withTimeout(5_000) { job.await() }.exceptionOrNull()
        assertTrue("expected JitenAccountChangedException, got $thrown", thrown is JitenAccountChangedException)
        val sessionB = repo.session()!!
        assertFalse(repo.isAccountCurrent(sessionA))
        assertNull(JitenCache(cacheFile).resolved(sessionA.owner, JitenCache.resolveKey(identity)))
        assertNull(JitenCache(cacheFile).resolved(sessionB.owner, JitenCache.resolveKey(identity)))
    }

    @Test
    fun `resolve failed response after rotation throws account changed`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val sessionA = repo.session()!!
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")

        val base = CompletableDeferred<Unit>()
        val gate = SignalingGate(base)
        transport.respondDelayed(503, """{}""", gate)
        transport.respond(200, """{"mastered":0}""")

        val job = async(Dispatchers.Default) {
            runCatching { repo.resolve(sessionA, identity) }
        }
        withTimeout(5_000) { gate.awaited.await() }

        repo.connect("ak_B").getOrThrow()
        base.complete(Unit)

        val thrown = withTimeout(5_000) { job.await() }.exceptionOrNull()
        assertTrue("expected JitenAccountChangedException, got $thrown", thrown is JitenAccountChangedException)
        assertNull(JitenCache(cacheFile).resolved(sessionA.owner, JitenCache.resolveKey(identity)))
    }

    @Test
    fun `status marks authenticated reads authoritative and fallback reads display-only`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        transport.respond(
            200,
            trackedBody(JitenKey(5, 0), JitenKey(6, 0), JitenKey(8, 0)),
        )
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        repo.syncKnown(session).getOrThrow()
        val key5 = JitenKey(5, 0)
        val key6 = JitenKey(6, 0)
        val key7 = JitenKey(7, 0)
        val key8 = JitenKey(8, 0)

        transport.respond(200, lookupBody(5, 7))
        val live = repo.status(session, key5)!!
        assertEquals(listOf(5, 7), live.states)
        assertTrue(live.tracked)
        assertTrue(live.authoritative)

        // Live read fails after cached states: display-only fallback without overwrite.
        transport.respond(503, """{}""")
        val fallback = repo.status(session, key5)!!
        assertEquals(listOf(5, 7), fallback.states)
        assertTrue(fallback.tracked)
        assertFalse(fallback.authoritative)
        assertEquals(listOf(5, 7), cache.states(session.owner, key5))

        // Tracked but never cached, live read fails: states unknown.
        transport.respond(503, """{}""")
        val trackedUnknown = repo.status(session, key6)!!
        assertNull(trackedUnknown.states)
        assertTrue(trackedUnknown.tracked)
        assertFalse(trackedUnknown.authoritative)

        // Not tracked and not cached: nothing known.
        transport.respond(503, """{}""")
        val untracked = repo.status(session, key7)!!
        assertNull(untracked.states)
        assertFalse(untracked.tracked)
        assertFalse(untracked.authoritative)

        // Revoked key (401) after a cached authoritative [1] read.
        transport.respond(200, lookupBody(1))
        val cachedOne = repo.status(session, key8)!!
        assertEquals(listOf(1), cachedOne.states)
        assertTrue(cachedOne.authoritative)

        transport.respond(401, """{"secret":"revoked"}""")
        val revoked = repo.status(session, key8)!!
        assertEquals(listOf(1), revoked.states)
        assertTrue(revoked.tracked)
        assertFalse(revoked.authoritative)
        assertEquals(listOf(1), cache.states(session.owner, key8))

        // An action on the revoked session re-fetches live, fails, and never
        // issues a set-state request or uses the cached state as actionable.
        val callsBefore = transport.calls.size
        transport.respond(401, """{"secret":"revoked"}""")
        val action = repo.setStatusAction(session, key8, JitenStatusAction.MASTER)
        assertTrue(action.isFailure)
        assertEquals(callsBefore + 1, transport.calls.size)
        assertFalse(transport.calls.any { it.url.endsWith("/srs/set-vocabulary-state") })
        assertEquals(listOf(1), cache.states(session.owner, key8))
    }

    @Test
    fun `status resolveStatuses and reviewWord publish and cache deck memberships`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val key = JitenKey(5, 0)

        transport.respond(200, lookupBody(0, decks = listOf(9)))
        val live = repo.status(session, key)!!
        assertEquals(listOf(0), live.states)
        assertEquals(listOf(9), live.decks)
        assertTrue(live.authoritative)
        assertEquals(listOf(9), cache.decks(session.owner, key))

        // Fallback refresh failure keeps cached decks as non-authoritative.
        transport.respond(503, """{}""")
        val fallback = repo.status(session, key)!!
        assertEquals(listOf(0), fallback.states)
        assertEquals(listOf(9), fallback.decks)
        assertFalse(fallback.authoritative)

        val identity = JitenWordIdentity(12, "食べる", "たべる", "食べる")
        val identityKey = JitenKey(12, 0)
        cache.bindOwner(session.owner)
        cache.putResolved(session.owner, JitenCache.resolveKey(identity), identityKey)
        transport.respond(
            200,
            jitenLookupBatchBody(listOf(listOf(0)), listOf(listOf(9, 11))),
        )
        val resolved = repo.resolveStatuses(session, listOf(identity)).getOrThrow()
        val snapshot = resolved.getValue(identity).snapshot
        assertEquals(listOf(0), snapshot.states)
        assertEquals(listOf(9, 11), snapshot.decks)
        assertTrue(snapshot.authoritative)
        assertEquals(listOf(9, 11), cache.decks(session.owner, identityKey))

        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(1, decks = listOf(3)))
        val reviewed = repo.reviewWord(session, key, JitenReviewRating.GOOD).getOrThrow()!!
        assertEquals(listOf(1), reviewed.states)
        assertEquals(listOf(3), reviewed.decks)
        assertTrue(reviewed.authoritative)
        assertEquals(listOf(3), cache.decks(session.owner, key))

        transport.respond(200, """{"success":true}""")
        transport.respond(503, """{}""")
        val reviewFallback = repo.reviewWord(session, key, JitenReviewRating.AGAIN).getOrThrow()!!
        assertEquals(listOf(1), reviewFallback.states)
        assertEquals(listOf(3), reviewFallback.decks)
        assertFalse(reviewFallback.authoritative)
    }

    @Test
    fun `owner mismatch isolates cache across rotation and restart`() = runBlocking {
        val identity = JitenWordIdentity(1, "食べる", "たべる", "食べる")
        val key = JitenKey(1, 0)

        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(key))
        transport.respond(200, resolvedBody(1, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(5))
        transport.respond(200, """{"global":{"rank":42,"percentage":0.12,"amount":7}}""")

        repo.connect("ak_A").getOrThrow()
        val sessionA = repo.session()!!
        val ownerA = sessionA.owner
        repo.syncKnown(sessionA).getOrThrow()
        assertEquals(key, repo.resolve(sessionA, identity))
        val liveA = repo.status(sessionA, key)!!
        assertEquals(listOf(5), liveA.states)
        assertTrue(liveA.tracked)
        assertTrue(liveA.authoritative)
        assertEquals(42, repo.frequency(sessionA, key)!!.global.rank)

        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_B").getOrThrow()
        val sessionB = repo.session()!!
        val ownerB = sessionB.owner
        assertNotEquals(ownerA, ownerB)
        val statsB = repo.syncStats(sessionB)!!
        assertEquals(0, statsB.trackedCount)
        assertEquals(0L, statsB.lastSyncAt)

        // B sees none of A's cache; misses go to the network and fail empty.
        transport.respond(503, """{}""")
        val statusB = repo.status(sessionB, key)!!
        assertNull(statusB.states)
        assertFalse(statusB.tracked)
        assertFalse(statusB.authoritative)

        val callsBeforeResolve = transport.calls.size
        transport.respond(503, """{}""")
        assertNull(repo.resolve(sessionB, identity))
        assertEquals(callsBeforeResolve + 1, transport.calls.size)

        val callsBeforeFrequency = transport.calls.size
        transport.respond(503, """{}""")
        assertNull(repo.frequency(sessionB, key))
        assertEquals(callsBeforeFrequency + 1, transport.calls.size)

        val reloaded = JitenCache(cacheFile)
        assertFalse(reloaded.hasSynced(ownerA))
        assertFalse(reloaded.hasSynced(ownerB))
        assertNull(reloaded.resolved(ownerB, JitenCache.resolveKey(identity)))
        assertNull(reloaded.states(ownerB, key))
        assertNull(reloaded.storedFrequency(ownerB, key))

        // A fresh repository on the same cache file with B's saved key still
        // reads empty, never A's data.
        val transport2 = RecordingTransport()
        transport2.respond(503, """{}""")
        transport2.respond(503, """{}""")
        transport2.respond(503, """{}""")
        val restarted = JitenRepository(
            Prefs(ctx, TestSecretCodec()),
            JitenClient(transport2),
            JitenCache(cacheFile),
            clock = { now },
        )
        val restartedSession = restarted.session()!!
        assertEquals(ownerB, restartedSession.owner)
        assertNotEquals(ownerA, restartedSession.owner)
        val restartedStats = restarted.syncStats(restartedSession)!!
        assertEquals(0, restartedStats.trackedCount)
        assertEquals(0L, restartedStats.lastSyncAt)
        val restartedStatus = restarted.status(restartedSession, key)!!
        assertNull(restartedStatus.states)
        assertFalse(restartedStatus.tracked)
        assertFalse(restartedStatus.authoritative)
        assertNull(restarted.resolve(restartedSession, identity))
        assertNull(restarted.frequency(restartedSession, key))
    }

    @Test
    fun `restart with another account key reads empty without deleting previous owner cache`() = runBlocking {
        val identity = JitenWordIdentity(1, "食べる", "たべる", "食べる")
        val key = JitenKey(1, 0)

        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(key))
        transport.respond(200, resolvedBody(1, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(5))
        transport.respond(200, """{"global":{"rank":42,"percentage":0.12,"amount":7}}""")
        repo.connect("ak_A").getOrThrow()
        val sessionA = repo.session()!!
        val ownerA = sessionA.owner
        repo.syncKnown(sessionA).getOrThrow()
        assertEquals(key, repo.resolve(sessionA, identity))
        assertEquals(listOf(5), repo.status(sessionA, key)!!.states)
        assertEquals(42, repo.frequency(sessionA, key)!!.global.rank)
        assertTrue(cacheFile.exists())

        // Simulate a restart where prefs already hold B's key but the cache
        // file still belongs to A (no normal connect clearing happened).
        assertTrue(Prefs(ctx, TestSecretCodec()).replaceJitenAccount("ak_B", -1, ""))
        val transport2 = RecordingTransport()
        transport2.respond(503, """{}""")
        transport2.respond(503, """{}""")
        transport2.respond(503, """{}""")
        val restarted = JitenRepository(
            Prefs(ctx, TestSecretCodec()),
            JitenClient(transport2),
            JitenCache(cacheFile),
            clock = { now },
        )
        val sessionB = restarted.session()!!
        val ownerB = sessionB.owner
        assertNotEquals(ownerA, ownerB)
        val restartedStats = restarted.syncStats(sessionB)!!
        assertEquals(0, restartedStats.trackedCount)
        assertEquals(0L, restartedStats.lastSyncAt)
        val statusB = restarted.status(sessionB, key)!!
        assertNull(statusB.states)
        assertFalse(statusB.tracked)
        assertFalse(statusB.authoritative)
        assertNull(restarted.resolve(sessionB, identity))
        assertNull(restarted.frequency(sessionB, key))

        // B's owner-scoped reads never delete or overwrite A's cache file.
        assertTrue(cacheFile.exists())
        val preserved = JitenCache(cacheFile)
        assertTrue(preserved.hasSynced(ownerA))
        assertEquals(1, preserved.trackedCount(ownerA))
        assertTrue(preserved.isTracked(ownerA, key))
        assertEquals(key, preserved.resolved(ownerA, JitenCache.resolveKey(identity)))
        assertEquals(listOf(5), preserved.states(ownerA, key))
        assertEquals(42, preserved.storedFrequency(ownerA, key)?.rank)
        assertFalse(preserved.hasSynced(ownerB))
        assertNull(preserved.states(ownerB, key))
        assertNull(preserved.resolved(ownerB, JitenCache.resolveKey(identity)))
    }

     @Test
    fun `setStatusAction re-checks live state and distinguishes applied, unchanged and unavailable read-back`() =
        runBlocking {
            transport.respond(200, """{"mastered":0}""")
            repo.connect("ak_A").getOrThrow()
            val session = repo.session()!!
            val owner = session.owner

            // NONE fails before any HTTP.
            val noHttpBefore = transport.calls.size
            assertTrue(repo.setStatusAction(session, JitenKey(1, 0), JitenStatusAction.NONE).isFailure)
            assertEquals(noHttpBefore, transport.calls.size)

            // Live fetch failure: failure, no set-state, cache unchanged.
            val key2 = JitenKey(2, 0)
            cache.bindOwner(owner)
            cache.putStates(owner, key2, listOf(4))
            val callsBefore2 = transport.calls.size
            transport.respond(503, """{}""")
            val liveFailed = repo.setStatusAction(session, key2, JitenStatusAction.MASTER)
            assertTrue(liveFailed.isFailure)
            assertEquals(callsBefore2 + 1, transport.calls.size)
            assertEquals(listOf(4), cache.states(owner, key2))
            assertFalse(transport.calls.any { it.url.endsWith("/srs/set-vocabulary-state") })

            // Live state blacklisted: early unchanged result, no set-state POST.
            val key3 = JitenKey(3, 0)
            val callsBefore3 = transport.calls.size
            transport.respond(200, lookupBody(3))
            val unchanged = repo.setStatusAction(session, key3, JitenStatusAction.MASTER).getOrThrow()
            assertFalse(unchanged.applied)
            assertFalse(unchanged.authoritative)
            assertEquals(listOf(3), unchanged.states)
            assertFalse(unchanged.tracked)
            assertEquals(callsBefore3 + 1, transport.calls.size)
            assertFalse(transport.calls.any { it.url.endsWith("/srs/set-vocabulary-state") })

            // MASTER on live [0]: set-state neverForget-add, re-read [5].
            val key4 = JitenKey(4, 0)
            transport.respond(200, lookupBody(0))
            transport.respond(200, """{"success":true}""")
            transport.respond(200, lookupBody(5))
            val appliedMaster = repo.setStatusAction(session, key4, JitenStatusAction.MASTER).getOrThrow()
            assertTrue(appliedMaster.applied)
            assertTrue(appliedMaster.authoritative)
            assertEquals(listOf(5), appliedMaster.states)
            assertFalse(appliedMaster.tracked)
            val masterCalls = transport.calls.takeLast(3)
            assertTrue(masterCalls.all { it.method == "POST" })
            assertTrue(masterCalls[0].url.endsWith("/reader/lookup-vocabulary"))
            assertTrue(masterCalls[1].url.endsWith("/srs/set-vocabulary-state"))
            assertTrue(masterCalls[1].body!!.contains("neverForget-add"))
            assertTrue(masterCalls[2].url.endsWith("/reader/lookup-vocabulary"))

            // UNMASTER on live [5]: set-state neverForget-remove, re-read [5,6].
            val key5 = JitenKey(5, 0)
            transport.respond(200, lookupBody(5))
            transport.respond(200, """{"success":true}""")
            transport.respond(200, lookupBody(5, 6))
            val appliedUnmaster = repo.setStatusAction(session, key5, JitenStatusAction.UNMASTER).getOrThrow()
            assertTrue(appliedUnmaster.applied)
            assertTrue(appliedUnmaster.authoritative)
            assertEquals(listOf(5, 6), appliedUnmaster.states)
            assertTrue(transport.calls.takeLast(3)[1].body!!.contains("neverForget-remove"))

            // Set-state succeeds, read-back fails: applied with unknown states.
            val key6 = JitenKey(6, 0)
            transport.respond(200, lookupBody(0))
            transport.respond(200, """{"success":true}""")
            transport.respond(503, """{}""")
            val noReadBack = repo.setStatusAction(session, key6, JitenStatusAction.MASTER).getOrThrow()
            assertTrue(noReadBack.applied)
            assertFalse(noReadBack.authoritative)
            assertNull(noReadBack.states)
            assertNull(cache.states(owner, key6))

            // Set-state fails: failure and cache unchanged.
            val key7 = JitenKey(7, 0)
            cache.putStates(owner, key7, listOf(0))
            transport.respond(200, lookupBody(0))
            transport.respond(500, """{}""")
            val writeFailed = repo.setStatusAction(session, key7, JitenStatusAction.MASTER)
            assertTrue(writeFailed.isFailure)
            assertEquals(listOf(0), cache.states(owner, key7))

            // Rotation during the set-state write: failure, stale fresh read
            // never lands in either account's cache.
            val key8 = JitenKey(8, 0)
            val writeBase = CompletableDeferred<Unit>()
            val writeGate = SignalingGate(writeBase)
            transport.respond(200, lookupBody(0))
            transport.respondDelayed(200, """{"success":true}""", writeGate)
            transport.respond(200, """{"mastered":0}""")
            transport.respond(200, lookupBody(5))
            val actionJob = async(Dispatchers.Default) {
                repo.setStatusAction(session, key8, JitenStatusAction.MASTER)
            }
            withTimeout(5_000) { writeGate.awaited.await() }
            repo.connect("ak_B").getOrThrow()
            writeBase.complete(Unit)

            val rotated = withTimeout(5_000) { actionJob.await() }
            assertTrue(rotated.exceptionOrNull() is JitenAccountChangedException)
            val ownerB = repo.session()!!.owner
            assertNull(JitenCache(cacheFile).states(owner, JitenKey(8, 0)))
            assertNull(JitenCache(cacheFile).states(ownerB, JitenKey(8, 0)))
        }

    @Test
    fun `resolveResult keeps request failures while resolve stays silent and both cache matches`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")

        transport.respond(503, """{}""")
        val failed = repo.resolveResult(session, identity)
        assertTrue(failed.isFailure)
        assertEquals(503, (failed.exceptionOrNull() as JitenApiException).statusCode)

        transport.respond(503, """{}""")
        assertNull(repo.resolve(session, identity))

        transport.respond(200, """{"resolved":[]}""")
        val empty = repo.resolveResult(session, identity)
        assertTrue(empty.isSuccess)
        assertNull(empty.getOrNull())

        transport.respond(200, resolvedBody(999, "食べる", "たべる", 1))
        val mismatch = repo.resolveResult(session, identity)
        assertTrue(mismatch.isSuccess)
        assertNull(mismatch.getOrNull())

        transport.respond(200, resolvedBody(123, "食べる", "たべる", 1))
        val key = repo.resolveResult(session, identity).getOrThrow()
        assertEquals(JitenKey(123, 1), key)
        assertEquals(key, cache.resolved(session.owner, JitenCache.resolveKey(identity)))
    }

    @Test
    fun `frequency returns null for a stale session without issuing a request`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        repo.disconnect().getOrThrow()
        val callsBefore = transport.calls.size

        assertNull(repo.frequency(session, JitenKey(1, 0)))
        assertEquals(callsBefore, transport.calls.size)
    }

    @Test
    fun `deck change A to B back to A does not revive an old save token`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val base = repo.session()!!
        assertTrue(repo.selectDeck(base, JitenStudyDeck(7, "A", 2)))
        val sessionA1 = repo.session()!!
        assertTrue(repo.selectDeck(sessionA1, JitenStudyDeck(8, "B", 2)))
        assertTrue(repo.selectDeck(repo.session()!!, JitenStudyDeck(7, "A", 2)))
        val sessionA2 = repo.session()!!

        assertEquals(sessionA1.deckId, sessionA2.deckId)
        assertNotEquals(sessionA1.deckRevision, sessionA2.deckRevision)
        assertTrue(repo.isAccountCurrent(sessionA1))
        assertFalse(repo.isDeckCurrent(sessionA1))
        assertTrue(repo.isDeckCurrent(sessionA2))

        val callsBefore = transport.calls.size
        val result = repo.addToDeck(sessionA1, JitenKey(1, 0), null)
        assertTrue(result.exceptionOrNull() is JitenAccountChangedException)
        assertEquals(callsBefore, transport.calls.size)
    }

     @Test
    fun `incomplete lookup responses cannot authorize or execute status writes`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val owner = session.owner
        val cachedKey = JitenKey(1, 0)
        cache.bindOwner(owner)
        cache.putStates(owner, cachedKey, listOf(1))

        // A malformed live read is display-only (cached states, not authoritative).
        transport.respond(200, "{}")
        val fallback = repo.status(session, cachedKey)!!
        assertEquals(listOf(1), fallback.states)
        assertTrue(fallback.tracked.not())
        assertFalse(fallback.authoritative)

        val setStateCallsBefore = transport.calls.count {
            it.url.endsWith("/srs/set-vocabulary-state")
        }
        for (body in listOf(
            "{}",
            """{"result":[]}""",
            """{"result":[[99]]}""",
            """{"result":[[99]],"decks":[[]]}""",
        )) {
            val key = JitenKey(2, 0)
            val callsBefore = transport.calls.size
            transport.respond(200, body)
            if (body.contains("\"decks\"")) {
                // Unknown state code is an unchanged result, never a write.
                val unchanged = repo.setStatusAction(session, key, JitenStatusAction.MASTER)
                    .getOrThrow()
                assertFalse(unchanged.applied)
                assertFalse(unchanged.authoritative)
                assertEquals(listOf(99), unchanged.states)
                assertEquals(callsBefore + 1, transport.calls.size)
            } else {
                val result = repo.setStatusAction(session, key, JitenStatusAction.MASTER)
                assertTrue("expected failure for $body", result.isFailure)
                assertEquals(callsBefore + 1, transport.calls.size)
            }
            assertEquals(
                setStateCallsBefore,
                transport.calls.count { it.url.endsWith("/srs/set-vocabulary-state") },
            )
        }

        // A valid empty inner row is an authoritative empty state and allows Master.
        val key3 = JitenKey(3, 0)
        transport.respond(200, """{"result":[[]],"decks":[[]]}""")
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(5))
        val applied = repo.setStatusAction(session, key3, JitenStatusAction.MASTER).getOrThrow()
        assertTrue(applied.applied)
        assertTrue(applied.authoritative)
        assertEquals(listOf(5), applied.states)
        assertEquals(setStateCallsBefore + 1, transport.calls.count {
            it.url.endsWith("/srs/set-vocabulary-state")
        })
    }

    @Test
    fun `connect commits key and deck atomically and preserves old account on commit failure`() =
        runBlocking {
            val deck = JitenStudyDeck(9, "Mining", 2)
            transport.respond(200, """{"mastered":0}""")
            repo.connect("ak_old").getOrThrow()
            val base = repo.session()!!
            assertTrue(repo.selectDeck(base, deck))
            val deckSession = repo.session()!!
            val oldOwner = deckSession.owner
            cache.bindOwner(oldOwner)
            cache.replaceTracked(oldOwner, listOf(JitenKey(5, 0)), 77)

            prefs.jitenCommitForTest = { false }
            transport.respond(200, """{"mastered":0}""")
            val failed = repo.connect("ak_new")
            prefs.jitenCommitForTest = null
            assertTrue(failed.exceptionOrNull() is JitenStorageException)
            assertEquals("ak_old", prefs.jitenApiKey)
            assertEquals(9, prefs.jitenDeckId)
            assertEquals("Mining", prefs.jitenDeckName)
            assertEquals("ak_old", repo.session()!!.apiKey)
            assertTrue(repo.isDeckCurrent(deckSession))
            assertTrue(cache.isTracked(oldOwner, JitenKey(5, 0)))

            transport.respond(200, """{"mastered":0}""")
            repo.connect("ak_new").getOrThrow()
            assertEquals("ak_new", prefs.jitenApiKey)
            assertEquals(-1, prefs.jitenDeckId)
            assertEquals("", prefs.jitenDeckName)
            assertFalse(cache.isTracked(oldOwner, JitenKey(5, 0)))
        }

    @Test
    fun `disconnect storage failure preserves account deck and cache and reports failure`() =
        runBlocking {
            val deck = JitenStudyDeck(9, "Mining", 2)
            transport.respond(200, """{"mastered":0}""")
            transport.respond(200, trackedBody(JitenKey(5, 0)))
            repo.connect("ak_A").getOrThrow()
            val base = repo.session()!!
            assertTrue(repo.selectDeck(base, deck))
            val session = repo.session()!!
            repo.syncKnown(session).getOrThrow()

            prefs.jitenCommitForTest = { false }
            val failed = repo.disconnect()
            prefs.jitenCommitForTest = null
            assertTrue(failed.exceptionOrNull() is JitenStorageException)
            assertEquals("ak_A", prefs.jitenApiKey)
            assertEquals(9, prefs.jitenDeckId)
            assertEquals("Mining", prefs.jitenDeckName)
            assertTrue(repo.isAccountCurrent(session))
            assertTrue(repo.isDeckCurrent(session))
            assertTrue(cache.hasSynced(session.owner))

            assertTrue(repo.disconnect().isSuccess)
            assertEquals("", prefs.jitenApiKey)
            assertEquals(-1, prefs.jitenDeckId)
            assertEquals("", prefs.jitenDeckName)
            assertFalse(repo.isAccountCurrent(session))
            assertFalse(cache.hasSynced(session.owner))
        }

    @Test
    fun `resolveStatuses batches misses and states while reusing cached resolutions`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(JitenKey(123, 1)))
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        repo.syncKnown(session).getOrThrow()
        val cachedIdentity = JitenWordIdentity(55, "猫", null, "猫")
        val cachedKey = JitenKey(55, 2)
        cache.bindOwner(session.owner)
        cache.putResolved(session.owner, JitenCache.resolveKey(cachedIdentity), cachedKey)
        val freshA = JitenWordIdentity(123, "食べる", "たべる", "食べた")
        val freshB = JitenWordIdentity(200, "飲む", "のむ", "飲んだ")
        val keyA = JitenKey(123, 1)
        val keyB = JitenKey(200, 0)

        val callsBefore = transport.calls.size
        transport.respond(
            200,
            resolvedRowsBody(
                resolvedRow(123, "食べる", "たべる", 1),
                resolvedRow(200, "飲む", "のむ", 0),
            ),
        )
        transport.respond(200, lookupBatchBody(listOf(55, 2), listOf(123, 1), listOf(200, 0)))

        val statuses = repo.resolveStatuses(
            session,
            listOf(cachedIdentity, freshA, freshB, freshA),
        ).getOrThrow()
        assertEquals(setOf(cachedIdentity, freshA, freshB), statuses.keys)
        assertEquals(
            JitenResolvedStatus(
                cachedKey,
                JitenStatusSnapshot(listOf(55, 2), tracked = false, authoritative = true),
            ),
            statuses[cachedIdentity],
        )
        assertEquals(
            JitenResolvedStatus(
                keyA,
                JitenStatusSnapshot(listOf(123, 1), tracked = true, authoritative = true),
            ),
            statuses[freshA],
        )
        assertEquals(
            JitenResolvedStatus(
                keyB,
                JitenStatusSnapshot(listOf(200, 0), tracked = false, authoritative = true),
            ),
            statuses[freshB],
        )
        assertEquals(callsBefore + 2, transport.calls.size)
        val resolveCall = transport.calls[callsBefore]
        assertEquals("POST", resolveCall.method)
        assertTrue(resolveCall.url.endsWith("/user/vocabulary/resolve-words"))
        assertEquals("ak_A", resolveCall.headers["X-Api-Key"])
        val resolveBody = resolveCall.body!!
        assertTrue(
            resolveBody.contains(
                "\"pairs\":[{\"word\":\"食べる\",\"reading\":\"たべる\"},{\"word\":\"飲む\",\"reading\":\"のむ\"}]",
            ),
        )
        assertFalse(resolveBody.contains("\"parseWords\":true"))
        val lookupCall = transport.calls[callsBefore + 1]
        assertTrue(lookupCall.url.endsWith("/reader/lookup-vocabulary"))
        assertEquals("{\"words\":[[55,2],[123,1],[200,0]]}", lookupCall.body)

        assertEquals(
            listOf(
                cachedIdentity to cachedKey,
                freshA to keyA,
                freshB to keyB,
            ),
            listOf(
                cachedIdentity to cache.resolved(session.owner, JitenCache.resolveKey(cachedIdentity)),
                freshA to cache.resolved(session.owner, JitenCache.resolveKey(freshA)),
                freshB to cache.resolved(session.owner, JitenCache.resolveKey(freshB)),
            ),
        )
        assertEquals(listOf(123, 1), cache.states(session.owner, keyA))
        assertEquals(listOf(200, 0), cache.states(session.owner, keyB))

        // Repeated call: cached resolutions skip the resolver and refresh states.
        val callsBeforeSecond = transport.calls.size
        transport.respond(200, lookupBatchBody(listOf(5), listOf(6, 5), listOf(4)))
        val refreshed = repo.resolveStatuses(session, listOf(cachedIdentity, freshA, freshB)).getOrThrow()
        assertEquals(callsBeforeSecond + 1, transport.calls.size)
        assertTrue(transport.calls[callsBeforeSecond].url.endsWith("/reader/lookup-vocabulary"))
        assertEquals(listOf(5), refreshed[cachedIdentity]!!.snapshot.states)
        assertEquals(listOf(6, 5), refreshed[freshA]!!.snapshot.states)
        assertEquals(listOf(4), refreshed[freshB]!!.snapshot.states)
        assertTrue(refreshed[freshA]!!.snapshot.authoritative)
        assertEquals(listOf(6, 5), cache.states(session.owner, keyA))
    }

    @Test
    fun `resolveStatuses rejects mismatched echoes and invalid reading indexes`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val wrongId = JitenWordIdentity(10, "あ", "あ", "あ")
        val wrongWord = JitenWordIdentity(11, "い", "い", "い")
        val wrongReading = JitenWordIdentity(12, "う", "う", "う")
        val missingIndex = JitenWordIdentity(13, "え", "え", "え")
        val negativeIndex = JitenWordIdentity(14, "お", "お", "お")
        val highIndex = JitenWordIdentity(15, "か", "か", "か")
        val validZero = JitenWordIdentity(16, "き", "き", "き")
        val validNullReading = JitenWordIdentity(17, "く", null, "く")
        val identities = listOf(
            wrongId, wrongWord, wrongReading, missingIndex,
            negativeIndex, highIndex, validZero, validNullReading,
        )
        transport.respond(
            200,
            resolvedRowsBody(
                resolvedRow(99, "あ", "あ", 0),
                resolvedRow(11, "違", "い", 0),
                resolvedRow(12, "う", "違", 0),
                resolvedRow(13, "え", "え", null),
                resolvedRow(14, "お", "お", -1),
                resolvedRow(15, "か", "か", 256),
                resolvedRow(16, "き", "き", 0),
                resolvedRow(17, "く", "", 255),
            ),
        )
        transport.respond(200, lookupBatchBody(listOf(1), emptyList()))

        val statuses = repo.resolveStatuses(session, identities).getOrThrow()
        assertEquals(setOf(validZero, validNullReading), statuses.keys)
        assertEquals(JitenKey(16, 0), statuses[validZero]!!.key)
        assertEquals(JitenKey(17, 255), statuses[validNullReading]!!.key)
        assertEquals(listOf<Int>(), statuses[validNullReading]!!.snapshot.states)
        val lookup = transport.last
        assertTrue(lookup.url.endsWith("/reader/lookup-vocabulary"))
        assertEquals("{\"words\":[[16,0],[17,255]]}", lookup.body)
        for (identity in listOf(wrongId, wrongWord, wrongReading, missingIndex, negativeIndex, highIndex)) {
            assertNull(cache.resolved(session.owner, JitenCache.resolveKey(identity)))
        }
        assertEquals(JitenKey(16, 0), cache.resolved(session.owner, JitenCache.resolveKey(validZero)))
        assertEquals(JitenKey(17, 255), cache.resolved(session.owner, JitenCache.resolveKey(validNullReading)))
        assertEquals(listOf(1), cache.states(session.owner, JitenKey(16, 0)))
    }

    @Test
    fun `resolveStatuses dedupes shared resolver pairs and reuses validated echo`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val first = JitenWordIdentity(123, "食べる", "たべる", "食べた")
        val second = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        val otherPack = JitenWordIdentity(999, "食べる", "たべる", "食べる")
        val callsBefore = transport.calls.size
        transport.respond(200, resolvedRowsBody(resolvedRow(123, "食べる", "たべる", 1)))
        transport.respond(200, lookupBody(5))

        val statuses = repo.resolveStatuses(session, listOf(first, second, otherPack)).getOrThrow()
        assertEquals(setOf(first, second), statuses.keys)
        assertEquals(JitenKey(123, 1), statuses[first]!!.key)
        assertEquals(JitenKey(123, 1), statuses[second]!!.key)
        assertEquals(listOf(5), statuses[first]!!.snapshot.states)
        assertEquals(statuses[first], statuses[second])
        assertEquals(callsBefore + 2, transport.calls.size)
        val resolveCall = transport.calls[callsBefore]
        assertTrue(resolveCall.url.endsWith("/user/vocabulary/resolve-words"))
        val resolveBody = resolveCall.body!!
        assertTrue(
            resolveBody.contains(
                "\"pairs\":[{\"word\":\"食べる\",\"reading\":\"たべる\"}]",
            ),
        )
        assertEquals(1, Regex("\"word\":").findAll(resolveBody).count())
        val lookupCall = transport.calls[callsBefore + 1]
        assertTrue(lookupCall.url.endsWith("/reader/lookup-vocabulary"))
        assertEquals("{\"words\":[[123,1]]}", lookupCall.body)
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(otherPack)))
    }

    @Test
    fun `resolveStatuses chunks deduplicated resolver pairs`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val identities = (0 until 501).map {
            JitenWordIdentity(1000 + it, "w$it", "r$it", "w$it")
        }
        val callsBefore = transport.calls.size
        transport.respond(200, """{"resolved":[]}""")
        transport.respond(200, """{"resolved":[]}""")

        val result = repo.resolveStatuses(session, identities).getOrThrow()
        assertTrue(result.isEmpty())
        assertEquals(callsBefore + 2, transport.calls.size)
        assertTrue(transport.calls[callsBefore].url.endsWith("/user/vocabulary/resolve-words"))
        assertTrue(transport.calls[callsBefore + 1].url.endsWith("/user/vocabulary/resolve-words"))
        val firstBody = transport.calls[callsBefore].body!!
        val secondBody = transport.calls[callsBefore + 1].body!!
        assertEquals(500, Regex("\"word\":").findAll(firstBody).count())
        assertEquals(1, Regex("\"word\":").findAll(secondBody).count())
        assertFalse(transport.calls.any { it.url.endsWith("/reader/lookup-vocabulary") })
    }

    @Test
    fun `setStatusAction is not cancelled by a concurrent newer eligible state read`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val key = JitenKey(4, 0)
        val liveBase = CompletableDeferred<Unit>()
        val liveGate = SignalingGate(liveBase)
        transport.respondDelayed(200, lookupBody(0), liveGate)
        transport.respond(200, lookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(5))

        val actionJob = async(Dispatchers.Default) {
            repo.setStatusAction(session, key, JitenStatusAction.MASTER)
        }
        withTimeout(5_000) { liveGate.awaited.await() }

        val concurrent = repo.status(session, key)!!
        assertEquals(
            JitenStatusSnapshot(listOf(0), tracked = false, authoritative = true),
            concurrent,
        )
        assertEquals(listOf(0), cache.states(session.owner, key))

        liveBase.complete(Unit)
        val update = withTimeout(5_000) { actionJob.await() }.getOrThrow()
        assertTrue(update.applied)
        assertEquals(listOf(5), update.states)
        assertEquals(listOf(5), cache.states(session.owner, key))
        val setCall = transport.calls.single { it.url.endsWith("/srs/set-vocabulary-state") }
        assertTrue(setCall.body!!.contains("neverForget-add"))
    }

    @Test
    fun `setStatusAction refuses delayed live state when newer read cached terminal state`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val key = JitenKey(4, 0)
        val liveBase = CompletableDeferred<Unit>()
        val liveGate = SignalingGate(liveBase)
        transport.respondDelayed(200, lookupBody(0), liveGate)
        transport.respond(200, lookupBody(6))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(5))

        val actionJob = async(Dispatchers.Default) {
            repo.setStatusAction(session, key, JitenStatusAction.MASTER)
        }
        withTimeout(5_000) { liveGate.awaited.await() }

        val newer = repo.status(session, key)!!
        assertEquals(
            JitenStatusSnapshot(listOf(6), tracked = false, authoritative = true),
            newer,
        )
        assertEquals(listOf(6), cache.states(session.owner, key))

        liveBase.complete(Unit)
        val update = withTimeout(5_000) { actionJob.await() }.getOrThrow()
        assertFalse(update.applied)
        assertEquals(listOf(6), update.states)
        assertEquals(listOf(6), cache.states(session.owner, key))
        assertFalse(transport.calls.any { it.url.endsWith("/srs/set-vocabulary-state") })
    }

    @Test
    fun `in-flight pre-review batch lookup cannot overwrite review refresh`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        val key = JitenKey(123, 1)
        cache.bindOwner(session.owner)
        cache.putResolved(session.owner, JitenCache.resolveKey(identity), key)

        val lookupBase = CompletableDeferred<Unit>()
        val lookupGate = SignalingGate(lookupBase)
        transport.respondDelayed(200, lookupBody(1, decks = listOf(3)), lookupGate)
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(5, decks = listOf(7)))

        val batchJob = async(Dispatchers.Default) {
            repo.resolveStatuses(session, listOf(identity))
        }
        withTimeout(5_000) { lookupGate.awaited.await() }

        val review = repo.reviewWord(session, key, JitenReviewRating.GOOD).getOrThrow()!!
        assertEquals(
            JitenStatusSnapshot(
                listOf(5),
                tracked = false,
                authoritative = true,
                decks = listOf(7),
            ),
            review,
        )
        assertEquals(listOf(5), cache.states(session.owner, key))
        assertEquals(listOf(7), cache.decks(session.owner, key))

        lookupBase.complete(Unit)
        val batch = withTimeout(5_000) { batchJob.await() }.getOrThrow()
        val resolved = batch.getValue(identity)
        assertEquals(key, resolved.key)
        assertEquals(listOf(5), resolved.snapshot.states)
        assertEquals(listOf(7), resolved.snapshot.decks)
        assertFalse(resolved.snapshot.authoritative)
        assertEquals(listOf(5), cache.states(session.owner, key))
        assertEquals(listOf(7), cache.decks(session.owner, key))
    }

    @Test
    fun `resolveStatuses handles empty and stale sessions without requests`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val callsBefore = transport.calls.size
        assertTrue(repo.resolveStatuses(session, emptyList()).getOrThrow().isEmpty())
        assertEquals(callsBefore, transport.calls.size)

        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        repo.disconnect().getOrThrow()
        val callsAfterDisconnect = transport.calls.size
        assertTrue(
            repo.resolveStatuses(session, listOf(identity)).exceptionOrNull()
                is JitenAccountChangedException,
        )
        assertTrue(
            repo.resolveStatuses(session, emptyList()).exceptionOrNull()
                is JitenAccountChangedException,
        )
        assertTrue(
            repo.resolveStatus(session, identity).exceptionOrNull()
                is JitenAccountChangedException,
        )
        assertEquals(callsAfterDisconnect, transport.calls.size)
    }

    @Test
    fun `resolveStatuses rotation during resolve or lookup fails and caches nothing`() = runBlocking {
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val sessionA = repo.session()!!
        val resolveBase = CompletableDeferred<Unit>()
        val resolveGate = SignalingGate(resolveBase)
        transport.respondDelayed(200, resolvedRowsBody(resolvedRow(123, "食べる", "たべる", 1)), resolveGate)
        transport.respond(200, """{"mastered":0}""")
        val job = async(Dispatchers.Default) { repo.resolveStatuses(sessionA, listOf(identity)) }
        withTimeout(5_000) { resolveGate.awaited.await() }
        repo.connect("ak_B").getOrThrow()
        resolveBase.complete(Unit)
        val resolveRotated = withTimeout(5_000) { job.await() }
        assertTrue(resolveRotated.exceptionOrNull() is JitenAccountChangedException)
        val sessionB = repo.session()!!
        assertNull(cache.resolved(sessionA.owner, JitenCache.resolveKey(identity)))
        assertNull(cache.resolved(sessionB.owner, JitenCache.resolveKey(identity)))
        assertNull(cache.states(sessionB.owner, JitenKey(123, 1)))
        assertFalse(transport.calls.any { it.url.endsWith("/reader/lookup-vocabulary") })

        transport.respond(200, resolvedRowsBody(resolvedRow(321, "猫", "ねこ", 2)))
        val lookupBase = CompletableDeferred<Unit>()
        val lookupGate = SignalingGate(lookupBase)
        transport.respondDelayed(200, lookupBatchBody(listOf(5)), lookupGate)
        transport.respond(200, """{"mastered":0}""")
        val other = JitenWordIdentity(321, "猫", "ねこ", "猫")
        val job2 = async(Dispatchers.Default) { repo.resolveStatuses(sessionB, listOf(other)) }
        withTimeout(5_000) { lookupGate.awaited.await() }
        repo.connect("ak_C").getOrThrow()
        lookupBase.complete(Unit)
        val lookupRotated = withTimeout(5_000) { job2.await() }
        assertTrue(lookupRotated.exceptionOrNull() is JitenAccountChangedException)
        val sessionC = repo.session()!!
        assertNull(cache.resolved(sessionB.owner, JitenCache.resolveKey(other)))
        assertNull(JitenCache(cacheFile).resolved(sessionB.owner, JitenCache.resolveKey(other)))
        assertNull(cache.resolved(sessionC.owner, JitenCache.resolveKey(other)))
        assertNull(JitenCache(cacheFile).states(sessionB.owner, JitenKey(321, 2)))
        assertNull(JitenCache(cacheFile).states(sessionC.owner, JitenKey(321, 2)))
    }

    @Test
    fun `resolveStatuses falls back on lookup failure and sanitizes resolver errors`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val identity = JitenWordIdentity(777, "行く", "いく", "行く")
        val key = JitenKey(777, 3)
        cache.bindOwner(session.owner)
        cache.putResolved(session.owner, JitenCache.resolveKey(identity), key)
        cache.putStates(session.owner, key, listOf(1))
        cache.replaceTracked(session.owner, listOf(key), now)

        transport.respond(503, """{"secret":"do-not-copy"}""")
        val fallback = repo.resolveStatuses(session, listOf(identity)).getOrThrow()
        val resolved = fallback.getValue(identity)
        assertEquals(key, resolved.key)
        assertEquals(
            JitenStatusSnapshot(listOf(1), tracked = true, authoritative = false),
            resolved.snapshot,
        )
        assertEquals(listOf(1), cache.states(session.owner, key))

        val missing = JitenWordIdentity(888, "書く", "かく", "書く")
        transport.respond(401, """{"secret":"do-not-copy"}""")
        val failed = repo.resolveStatuses(session, listOf(missing))
        val error = failed.exceptionOrNull() as JitenApiException
        assertEquals(401, error.statusCode)
        assertFalse(error.message!!.contains("do-not-copy"))
        assertNull(error.cause)
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(missing)))
    }

    @Test
    fun `reviewWord posts fresh request ids, refreshes state and caches tracked status`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(JitenKey(123, 1)))
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        repo.syncKnown(session).getOrThrow()
        val key = JitenKey(123, 1)

        val callsBefore = transport.calls.size
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(5))
        val first = repo.reviewWord(session, key, JitenReviewRating.GOOD).getOrThrow()!!
        assertEquals(JitenStatusSnapshot(listOf(5), tracked = true, authoritative = true), first)
        assertEquals(listOf(5), cache.states(session.owner, key))
        assertEquals(callsBefore + 2, transport.calls.size)
        val reviewCall = transport.calls[callsBefore]
        assertEquals("POST", reviewCall.method)
        assertTrue(reviewCall.url.endsWith("/srs/review"))
        assertEquals("ak_A", reviewCall.headers["X-Api-Key"])
        val reviewBody = reviewCall.body!!
        assertTrue(reviewBody.contains("\"wordId\":123"))
        assertTrue(reviewBody.contains("\"readingIndex\":1"))
        assertTrue(reviewBody.contains("\"rating\":3"))
        val firstRequestId = Regex("\"clientRequestId\":\"([^\"]+)\"")
            .find(reviewBody)!!.groupValues[1]
        assertTrue(firstRequestId.isNotBlank())
        val lookupCall = transport.calls[callsBefore + 1]
        assertTrue(lookupCall.url.endsWith("/reader/lookup-vocabulary"))
        assertEquals("{\"words\":[[123,1]]}", lookupCall.body)

        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(1, 5))
        val second = repo.reviewWord(session, key, JitenReviewRating.AGAIN).getOrThrow()!!
        assertEquals(JitenStatusSnapshot(listOf(1, 5), tracked = true, authoritative = true), second)
        assertEquals(listOf(1, 5), cache.states(session.owner, key))
        val secondBody = transport.calls[callsBefore + 2].body!!
        assertTrue(secondBody.contains("\"rating\":1"))
        val secondRequestId = Regex("\"clientRequestId\":\"([^\"]+)\"")
            .find(secondBody)!!.groupValues[1]
        assertNotEquals(firstRequestId, secondRequestId)
    }

    @Test
    fun `reviewWord accepts hard and easy ratings`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val key = JitenKey(123, 1)

        for ((rating, value) in listOf(
            JitenReviewRating.HARD to 2,
            JitenReviewRating.EASY to 4,
        )) {
            val callsBefore = transport.calls.size
            transport.respond(200, """{"success":true}""")
            transport.respond(200, lookupBody(value))
            val snapshot = repo.reviewWord(session, key, rating).getOrThrow()!!
            assertEquals(
                JitenStatusSnapshot(listOf(value), tracked = false, authoritative = true),
                snapshot,
            )
            val reviewBody = transport.calls[callsBefore].body!!
            assertEquals("POST", transport.calls[callsBefore].method)
            assertTrue(reviewBody, reviewBody.contains("\"rating\":$value"))
            assertTrue(reviewBody, reviewBody.contains("\"wordId\":123"))
            assertTrue(reviewBody, reviewBody.contains("\"readingIndex\":1"))
        }
    }

    @Test
    fun `reviewWord failure never reports success or touches cache`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val key = JitenKey(123, 1)
        cache.bindOwner(session.owner)
        cache.putStates(session.owner, key, listOf(1))

        val callsBefore = transport.calls.size
        transport.respond(503, """{"secret":"do-not-copy"}""")
        val failed = repo.reviewWord(session, key, JitenReviewRating.GOOD)
        val error = failed.exceptionOrNull() as JitenApiException
        assertEquals(503, error.statusCode)
        assertFalse(error.message!!.contains("do-not-copy"))
        assertEquals(callsBefore + 1, transport.calls.size)
        assertTrue(transport.calls.last().url.endsWith("/srs/review"))
        assertEquals(listOf(1), cache.states(session.owner, key))

        transport.respond(401, """{"secret":"do-not-copy"}""")
        val unauthorized = repo.reviewWord(session, key, JitenReviewRating.AGAIN)
        val unauthorizedError = unauthorized.exceptionOrNull() as JitenApiException
        assertEquals(401, unauthorizedError.statusCode)
        assertFalse(unauthorizedError.message!!.contains("do-not-copy"))
        assertEquals(listOf(1), cache.states(session.owner, key))
    }

    @Test
    fun `reviewWord read-back failure returns non-authoritative cached snapshot`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val key = JitenKey(123, 1)
        cache.bindOwner(session.owner)
        cache.putStates(session.owner, key, listOf(1))
        cache.replaceTracked(session.owner, listOf(key), now)

        transport.respond(200, """{"success":true}""")
        transport.respond(503, """{"secret":"do-not-copy"}""")
        val snapshot = repo.reviewWord(session, key, JitenReviewRating.GOOD).getOrThrow()!!
        assertEquals(
            JitenStatusSnapshot(listOf(1), tracked = true, authoritative = false),
            snapshot,
        )
        assertEquals(listOf(1), cache.states(session.owner, key))
    }

    @Test
    fun `reviewWord stale session is a no-op and rotation during review fails`() = runBlocking {
        val key = JitenKey(123, 1)
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val stale = repo.session()!!
        repo.disconnect().getOrThrow()
        val callsBefore = transport.calls.size
        val staleResult = repo.reviewWord(stale, key, JitenReviewRating.GOOD)
        assertTrue(staleResult.exceptionOrNull() is JitenAccountChangedException)
        assertEquals(callsBefore, transport.calls.size)

        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val reviewBase = CompletableDeferred<Unit>()
        val reviewGate = SignalingGate(reviewBase)
        transport.respondDelayed(200, """{"success":true}""", reviewGate)
        transport.respond(200, """{"mastered":0}""")
        val job = async(Dispatchers.Default) { repo.reviewWord(session, key, JitenReviewRating.GOOD) }
        withTimeout(5_000) { reviewGate.awaited.await() }
        repo.connect("ak_B").getOrThrow()
        reviewBase.complete(Unit)
        val rotated = withTimeout(5_000) { job.await() }
        assertTrue(rotated.exceptionOrNull() is JitenAccountChangedException)
        val sessionB = repo.session()!!
        assertNull(cache.states(session.owner, key))
        assertNull(cache.states(sessionB.owner, key))
        assertFalse(transport.calls.any { it.url.endsWith("/reader/lookup-vocabulary") })
    }

    @Test
    fun `reviewWord rotation during state refresh fails without caching either account`() = runBlocking {
        val key = JitenKey(123, 1)
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val lookupBase = CompletableDeferred<Unit>()
        val lookupGate = SignalingGate(lookupBase)
        transport.respond(200, """{"success":true}""")
        transport.respondDelayed(200, lookupBody(5), lookupGate)
        transport.respond(200, """{"mastered":0}""")
        val job = async(Dispatchers.Default) { repo.reviewWord(session, key, JitenReviewRating.GOOD) }
        withTimeout(5_000) { lookupGate.awaited.await() }
        repo.connect("ak_B").getOrThrow()
        lookupBase.complete(Unit)
        val rotated = withTimeout(5_000) { job.await() }
        assertTrue(rotated.exceptionOrNull() is JitenAccountChangedException)
        val sessionB = repo.session()!!
        assertNull(cache.states(session.owner, key))
        assertNull(JitenCache(cacheFile).states(session.owner, key))
        assertNull(JitenCache(cacheFile).states(sessionB.owner, key))
    }

    @Test
    fun `frequency uses fresh cache, stale fallback on failure, and refetches after ttl`() = runBlocking {
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val session = repo.session()!!
        val key = JitenKey(42, 0)
        now = 1000L

        transport.respond(200, """{"global":{"rank":42,"percentage":0.12,"amount":7}}""")
        val first = repo.frequency(session, key)!!
        assertEquals(42, first.global.rank)
        assertEquals(0.12, first.global.percentage, 0.0)
        val callsAfterFirst = transport.calls.size

        now += 500
        val cached = repo.frequency(session, key)!!
        assertEquals(42, cached.global.rank)
        assertEquals(callsAfterFirst, transport.calls.size)

        now += 8L * 24 * 60 * 60 * 1000
        transport.respond(503, """{}""")
        val stale = repo.frequency(session, key)!!
        assertEquals(42, stale.global.rank)
        assertEquals(callsAfterFirst + 1, transport.calls.size)

        transport.respond(200, """{"global":{"rank":99,"percentage":0.5,"amount":3}}""")
        val fresh = repo.frequency(session, key)!!
        assertEquals(99, fresh.global.rank)
        assertEquals(callsAfterFirst + 2, transport.calls.size)
        assertEquals(99, cache.storedFrequency(session.owner, key)?.rank)
        assertEquals(now, cache.storedFrequency(session.owner, key)?.fetchedAtMs)
    }
}
