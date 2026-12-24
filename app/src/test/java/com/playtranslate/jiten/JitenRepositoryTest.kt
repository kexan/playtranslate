package com.playtranslate.jiten

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.TestSecretCodec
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
    fun setUp() = resetState()

    private fun resetState() {
        sp().edit().clear().commit()
        prefs = Prefs(ctx, TestSecretCodec())
        cacheFile.delete()
        cache = JitenCache(cacheFile)
        transport.calls.clear()
        now = 1000L
        repo = JitenRepository(prefs, JitenClient(transport), cache, clock = { now })
    }

    @After
    fun tearDown() {
        sp().edit().clear().commit()
        dir.deleteRecursively()
    }

    private fun sp() = ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    private suspend fun connectAs(key: String): JitenSession {
        transport.respond(200, jitenValidateBody())
        repo.connect(key).getOrThrow()
        return repo.session()!!
    }

    private suspend fun connectA(): JitenSession = connectAs("ak_A")

    private suspend fun selectDeck(
        session: JitenSession,
        deckId: Int,
        name: String,
    ): JitenSession = selectDeck(session, JitenStudyDeck(deckId, name, 2))

    private suspend fun selectDeck(session: JitenSession, deck: JitenStudyDeck): JitenSession {
        assertTrue(repo.selectDeck(session, deck))
        return repo.session()!!
    }

    private suspend fun aToBToA(base: JitenSession): Pair<JitenSession, JitenSession> {
        val a1 = selectDeck(base, 7, "A")
        val b = selectDeck(a1, 8, "B")
        return a1 to selectDeck(b, 7, "A")
    }

    private suspend fun seedAccount(
        key: String = "ak_A",
        deckId: Int = -1,
        deckName: String = "",
        tracked: List<JitenKey> = emptyList(),
    ): JitenSession {
        val session = connectAs(key)
        transport.respond(200, jitenKeysBody(*tracked.toTypedArray()))
        if (tracked.isNotEmpty()) repo.syncKnown(session).getOrThrow()
        return if (deckId >= 0) selectDeck(session, deckId, deckName) else session
    }

    private fun seedResolved(owner: String, identity: JitenWordIdentity, key: JitenKey) {
        cache.bindOwner(owner)
        cache.putResolved(owner, JitenCache.resolveKey(identity), key)
    }

    private suspend fun seedOwnerWithData(key: JitenKey, identity: JitenWordIdentity): JitenSession {
        val session = seedAccount(tracked = listOf(key))
        transport.respond(200, jitenResolvedBody(identity.packId, identity.word, identity.reading ?: "", 0))
        transport.respond(200, jitenLookupBody(5))
        transport.respond(200, """{"global":{"rank":42,"percentage":0.12,"amount":7}}""")
        assertEquals(key, repo.resolve(session, identity))
        val live = repo.status(session, key)!!
        assertEquals(listOf(5), live.states)
        assertTrue(live.tracked)
        assertTrue(live.authoritative)
        assertEquals(42, repo.frequency(session, key)!!.global.rank)
        return session
    }

    private suspend fun assertEmptyCacheView(
        repo: JitenRepository,
        transport: RecordingTransport,
        session: JitenSession,
        identity: JitenWordIdentity,
        key: JitenKey,
    ) {
        val stats = repo.syncStats(session)!!
        assertEquals(0, stats.trackedCount)
        assertEquals(0L, stats.lastSyncAt)
        transport.respond(503, """{}""")
        val status = repo.status(session, key)!!
        assertNull(status.states)
        assertFalse(status.tracked)
        assertFalse(status.authoritative)
        val callsBefore = transport.calls.size
        transport.respond(503, """{}""")
        assertNull(repo.resolve(session, identity))
        assertEquals(callsBefore + 1, transport.calls.size)
        val callsBeforeFrequency = transport.calls.size
        transport.respond(503, """{}""")
        assertNull(repo.frequency(session, key))
        assertEquals(callsBeforeFrequency + 1, transport.calls.size)
    }

    private fun stateWriteCalls() = transport.calls.count {
        it.url.endsWith("/srs/set-vocabulary-state")
    }

    private fun assertPrefsDeck(deckId: Int, name: String) {
        assertEquals(deckId, prefs.jitenDeckId)
        assertEquals(name, prefs.jitenDeckName)
    }

    private fun assertPrefsAccount(key: String, deckId: Int = -1, name: String = "") {
        assertEquals(key, prefs.jitenApiKey)
        assertPrefsDeck(deckId, name)
    }

    @Test
    fun `connect validates before saving and detects failed persistence`() = runBlocking {
        // Revoked key: validation fails, nothing saved.
        transport.respond(401, """{"secret":"do-not-copy"}""")
        assertTrue(repo.connect("ak_bad").isFailure)
        assertPrefsAccount("")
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
        brokenTransport.respond(200, jitenValidateBody())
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
        connectAs("ak_candidate")
        assertPrefsAccount("ak_candidate")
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
        JitenCache(cacheFile).apply {
            bindOwner(ownerOld)
            replaceTracked(ownerOld, listOf(JitenKey(5, 0)), 77)
        }

        // Old ciphertext decrypts, but the candidate cannot be verified.
        val badPrefs = Prefs(ctx, rejectingSecretCodec("ak_bad"))
        val badTransport = RecordingTransport()
        badTransport.respond(200, jitenValidateBody())
        val badRepo = JitenRepository(badPrefs, JitenClient(badTransport), JitenCache(cacheFile), clock = { now })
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
        val oldSession = seedAccount("ak_old", 9, "Mining", listOf(JitenKey(5, 0)))
        val oldOwner = oldSession.owner
        assertTrue(cache.isTracked(oldOwner, JitenKey(5, 0)))
        connectAs("ak_new")
        assertPrefsAccount("ak_new")
        assertFalse(cache.hasSynced(oldOwner))
        assertFalse(cache.isTracked(oldOwner, JitenKey(5, 0)))
        assertFalse(repo.isAccountCurrent(oldSession))
        assertEquals(jitenAccountOwner("ak_new"), repo.session()!!.owner)

        // Set the old account back up, then fail replacement validation.
        val keptSession = seedAccount("ak_old", 9, "Mining", listOf(JitenKey(5, 0)))
        transport.respond(401, """{}""")
        assertTrue(repo.connect("ak_bad").isFailure)
        assertPrefsAccount("ak_old", 9, "Mining")
        assertTrue(cache.hasSynced(oldOwner))
        assertTrue(cache.isTracked(oldOwner, JitenKey(5, 0)))
        assertTrue(repo.isAccountCurrent(keptSession))
        assertEquals(1, repo.syncStats(keptSession)!!.trackedCount)
    }

    @Test
    fun `pending connect does not resurrect an account after disconnect`() = runBlocking {
        val gate = JitenGate()
        transport.respondDelayed(200, jitenValidateBody(), gate)
        val job = async(Dispatchers.Default) { repo.connect("ak_new") }
        withTimeout(5_000) { gate.entered.await() }
        assertFalse(transport.calls.isEmpty())
        repo.disconnect()
        gate.release()
        val result = withTimeout(5_000) { job.await() }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is JitenAccountChangedException)
        assertPrefsAccount("")
        assertNull(repo.session())
    }

    @Test
    fun `disconnect clears key deck cache and invalidates sessions`() = runBlocking {
        val deck = JitenStudyDeck(9, "Mining", 2)
        val session = seedAccount("ak_A", 9, "Mining", listOf(JitenKey(5, 0)))
        assertTrue(cache.hasSynced(session.owner))
        repo.disconnect()
        assertPrefsAccount("")
        assertNull(repo.session())
        assertFalse(repo.isConfigured)
        assertFalse(repo.isAccountCurrent(session))
        assertFalse(cache.hasSynced(session.owner))
        assertNull(repo.syncStats(session))
        assertFalse(repo.selectDeck(session, deck))
        assertPrefsDeck(-1, "")
    }

    @Test
    fun `syncKnown stores tracked keys for the session and dedupes concurrent calls`() = runBlocking {
        val session = connectA()
        val gate = JitenGate()
        transport.respondDelayed(200, jitenKeysBody(JitenKey(1, 0), JitenKey(2, 1)), gate)
        val first = async(Dispatchers.Default) { repo.syncKnown(session) }
        withTimeout(5_000) { gate.entered.await() }

        val second = repo.syncKnown(session)
        assertTrue(second.exceptionOrNull() is JitenBusyException)
        gate.release()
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
        val session = connectA()
        val gate = JitenGate()
        transport.respondDelayed(200, jitenKeysBody(JitenKey(1, 0)), gate)
        val job = async(Dispatchers.Default) { repo.syncKnown(session) }
        withTimeout(5_000) { gate.entered.await() }

        repo.disconnect()
        gate.release()
        val result = withTimeout(5_000) { job.await() }
        assertTrue(result.exceptionOrNull() is JitenAccountChangedException)
        assertFalse(cache.hasSynced(session.owner))
        assertNull(repo.syncStats(session))
        assertFalse(JitenCache(cacheFile).hasSynced(session.owner))
    }

    @Test
    fun `deck selection validates the session under the lock`() = runBlocking {
        val deck = JitenStudyDeck(7, "Mining", 2)
        connectA()

        // Stale session after disconnect is rejected without touching prefs.
        val stale = repo.session()!!
        repo.disconnect()
        assertFalse(repo.selectDeck(stale, deck))
        assertPrefsDeck(-1, "")

        // Current session selects the deck.
        val oldDeckSession = connectA()
        selectDeck(oldDeckSession, deck)
        assertPrefsDeck(7, "Mining")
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
        val session = connectA()
        assertFalse(repo.selectDeck(session, JitenStudyDeck(8, "Paused", 2, isActive = false)))
        assertFalse(repo.selectDeck(session, JitenStudyDeck(9, "Dynamic", 3, isActive = true)))
        assertPrefsDeck(-1, "")
        assertFalse(prefs.jitenDeckIsActive)
        assertEquals(-1, repo.session()!!.deckId)
    }

    @Test
    fun `deckContainsWord fetches live keys and rejects stale binding`() = runBlocking {
        val base = connectA()
        val session = selectDeck(base, 7, "Mining")
        val key = JitenKey(10, 2)
        prefs.jitenDeckIsActive = false
        transport.respond(200, jitenKeysBody(JitenKey(10, 2), JitenKey(11, 0)))
        assertEquals(true, repo.deckContainsWord(session, key).getOrThrow())
        assertTrue(transport.last.url.endsWith("/srs/study-decks/7/word-keys"))
        prefs.jitenDeckIsActive = true
        transport.respond(200, jitenKeysBody(JitenKey(11, 0)))
        assertEquals(false, repo.deckContainsWord(session, key).getOrThrow())
        val callsBefore = transport.calls.size
        selectDeck(session, 8, "Other")
        val stale = repo.deckContainsWord(session, key)
        assertTrue(stale.exceptionOrNull() is JitenAccountChangedException)
        assertEquals(callsBefore, transport.calls.size)
    }

    @Test
    fun `invalidateDeckIfCurrent only clears the matching current deck`() = runBlocking {
        val base = connectA()
        val session7 = selectDeck(base, 7, "Mining")
        val rev7 = repo.currentDeckRevision()
        assertFalse(repo.invalidateDeckIfCurrent(session7, 8))
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(rev7, repo.currentDeckRevision())
        val session8 = selectDeck(session7, 8, "Other")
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
        val sessionB = connectAs("ak_B")
        selectDeck(sessionB, 9, "Third")
        val revB = repo.currentDeckRevision()
        assertFalse(repo.invalidateDeckIfCurrent(session8, 8))
        assertTrue(prefs.jitenDeckIsActive)
        assertEquals(9, prefs.jitenDeckId)
        assertEquals(revB, repo.currentDeckRevision())
    }

    @Test
    fun `invalidateDeckIfCurrent ignores stale A to B to A binding`() = runBlocking {
        val base = connectA()
        val (a1, a2) = aToBToA(base)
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
        val base = connectA()
        val a1 = selectDeck(base, 7, "A")
        val gate = JitenGate()
        transport.respondDelayed(200, jitenStudyDecksBody(JitenStudyDeck(7, "A", 2, isActive = false)), gate)
        val job = async(Dispatchers.Default) { repo.studyDecks(a1) }
        withTimeout(5_000) { gate.entered.await() }

        selectDeck(a1, 8, "B")
        val a2 = selectDeck(repo.session()!!, 7, "A")
        val revA2 = repo.currentDeckRevision()
        val changesA2 = repo.deckChanges.value
        assertTrue(prefs.jitenDeckIsActive)
        gate.release()
        val staleResult = withTimeout(5_000) { job.await() }
        assertTrue(staleResult.isSuccess)
        assertTrue("stale response must not clear the newer binding", prefs.jitenDeckIsActive)
        assertEquals(7, prefs.jitenDeckId)
        assertEquals(revA2, repo.currentDeckRevision())
        assertEquals(changesA2, repo.deckChanges.value)

        // The current binding's response still refreshes normally.
        transport.respond(200, jitenStudyDecksBody(JitenStudyDeck(7, "A", 2, isActive = false)))
        assertTrue(repo.studyDecks(a2).isSuccess)
        assertFalse(prefs.jitenDeckIsActive)
        assertTrue(repo.currentDeckRevision() > revA2)
        assertFalse(repo.isDeckCurrent(a2))
    }

    @Test
    fun `studyDecks refreshes selected active state and addToDeck refuses inactive destination`() = runBlocking {
        val base = connectA()
        val session = selectDeck(base, 7, "Mining")
        assertTrue(prefs.jitenDeckIsActive)
        assertTrue(repo.isDeckCurrent(session))
        transport.respond(200, jitenStudyDecksBody(JitenStudyDeck(7, "Mining", 2, isActive = false)))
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
        val baseSession = connectA()
        val session = selectDeck(baseSession, deck)

        // Deck changes while a failing add is in flight: the accepted dispatch
        // keeps the server's failure instead of inventing an account change.
        val deckGate = JitenGate()
        transport.respondDelayed(503, """{}""", deckGate)
        val deckJob = async(Dispatchers.Default) { repo.addToDeck(session, JitenKey(1, 0), null) }
        withTimeout(5_000) { deckGate.entered.await() }
        selectDeck(session, 8, "Other")
        deckGate.release()
        val deckResult = withTimeout(5_000) { deckJob.await() }
        val deckError = deckResult.exceptionOrNull()
        assertTrue("expected server failure, got $deckError", deckError is JitenApiException)
        assertEquals(503, (deckError as JitenApiException).statusCode)

        // Account rotates while a failing add is in flight.
        val sessionAfterDeck = repo.session()!!
        val accountGate = JitenGate()
        transport.respondDelayed(503, """{}""", accountGate)
        val accountJob = async(Dispatchers.Default) {
            repo.addToDeck(sessionAfterDeck, JitenKey(1, 0), null)
        }
        withTimeout(5_000) { accountGate.entered.await() }
        connectAs("ak_B")
        accountGate.release()
        val accountResult = withTimeout(5_000) { accountJob.await() }
        assertTrue(accountResult.exceptionOrNull() is JitenAccountChangedException)
    }

    @Test
    fun `addToDeck accepted response survives same-account deck switch during flight`() = runBlocking {
        val base = connectA()
        val session = selectDeck(base, 7, "Mining")
        val gate = JitenGate()
        transport.respondDelayed(200, jitenAddBody(sentenceStored = true), gate)
        val job = async(Dispatchers.Default) { repo.addToDeck(session, JitenKey(1, 0), null) }
        withTimeout(5_000) { gate.entered.await() }
        selectDeck(session, 8, "Other")
        gate.release()
        val result = withTimeout(5_000) { job.await() }
        val response = result.getOrThrow()
        assertTrue(response.success)
        assertEquals(true, response.sentenceStored)
        assertEquals(1, transport.calls.count { it.url.endsWith("/srs/study-decks/7/words") })
        assertEquals(0, transport.calls.count { it.url.endsWith("/srs/study-decks/8/words") })
    }

    @Test
    fun `resolve validates echoed pair and pack id then caches`() = runBlocking {
        val session = connectA()
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        transport.respond(200, jitenResolvedBody(123, "食べる", "たべる", 1))
        val key = repo.resolve(session, identity)
        assertEquals(JitenKey(123, 1), key)
        val callsAfterFirst = transport.calls.size
        assertEquals(key, repo.resolve(session, identity))
        assertEquals(callsAfterFirst, transport.calls.size)

        // Echoed pack id, word or reading mismatch -> null, not cached.
        for ((wrong, body) in listOf(
            JitenWordIdentity(200, "飲む", "のむ", "飲む") to jitenResolvedBody(999, "飲む", "のむ", 0),
            JitenWordIdentity(300, "書く", "かく", "書く") to jitenResolvedBody(300, "読む", "かく", 0),
            JitenWordIdentity(400, "行く", "いく", "行く") to jitenResolvedBody(400, "行く", "ゆく", 0),
        )) {
            transport.respond(200, body)
            assertNull(repo.resolve(session, wrong))
            assertNull(cache.resolved(session.owner, JitenCache.resolveKey(wrong)))
        }

        // Missing reading is compared against the echoed empty reading.
        val noReading = JitenWordIdentity(500, "猫", null, "猫")
        transport.respond(200, jitenResolvedBody(500, "猫", "", 2))
        assertEquals(JitenKey(500, 2), repo.resolve(session, noReading))
    }

    @Test
    fun `resolve requires an explicit reading index in range and caches nothing otherwise`() = runBlocking {
        val session = connectA()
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
        transport.respond(200, jitenResolvedBody(123, "食べる", "たべる", 255))
        assertEquals(JitenKey(123, 255), repo.resolve(session, identity))
        assertEquals(JitenKey(123, 255), cache.resolved(session.owner, cacheKey))
        assertEquals(callsBefore + 1, transport.calls.size)
    }

    @Test
    fun `resolve rotation during gated success or failure throws account changed and caches nothing`() = runBlocking {
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        val cacheKey = JitenCache.resolveKey(identity)
        for ((code, body) in listOf(
            200 to jitenResolvedBody(123, "食べる", "たべる", 1),
            503 to "{}",
        )) {
            resetState()
            val sessionA = connectA()
            val gate = JitenGate()
            transport.respondDelayed(code, body, gate)
            val job = async(Dispatchers.Default) {
                runCatching { repo.resolve(sessionA, identity) }
            }
            withTimeout(5_000) { gate.entered.await() }

            connectAs("ak_B")
            gate.release()
            val thrown = withTimeout(5_000) { job.await() }.exceptionOrNull()
            assertTrue("expected JitenAccountChangedException, got $thrown", thrown is JitenAccountChangedException)
            val sessionB = repo.session()!!
            assertFalse(repo.isAccountCurrent(sessionA))
            assertNull(JitenCache(cacheFile).resolved(sessionA.owner, cacheKey))
            assertNull(JitenCache(cacheFile).resolved(sessionB.owner, cacheKey))
        }
    }

    @Test
    fun `status marks authenticated reads authoritative and fallback reads display-only`() = runBlocking {
        val session = seedAccount(
            tracked = listOf(JitenKey(5, 0), JitenKey(6, 0), JitenKey(8, 0)),
        )
        val key5 = JitenKey(5, 0)
        val key6 = JitenKey(6, 0)
        val key7 = JitenKey(7, 0)
        val key8 = JitenKey(8, 0)
        transport.respond(200, jitenLookupBody(5, 7))
        val live = repo.status(session, key5)!!
        assertEquals(JitenStatusSnapshot(listOf(5, 7), true, true), live)

        // Live read failure falls back to cached states (display-only) without
        // overwriting them; tracked-but-uncached and untracked stay unknown.
        for ((key, states, tracked) in listOf(
            Triple(key5, listOf(5, 7), true),
            Triple(key6, null, true),
            Triple(key7, null, false),
        )) {
            transport.respond(503, """{}""")
            assertEquals(JitenStatusSnapshot(states, tracked, false), repo.status(session, key))
        }
        assertEquals(listOf(5, 7), cache.states(session.owner, key5))

        // Revoked key (401) after a cached authoritative [1] read.
        transport.respond(200, jitenLookupBody(1))
        val cachedOne = repo.status(session, key8)!!
        assertEquals(JitenStatusSnapshot(listOf(1), true, true), cachedOne)
        transport.respond(401, """{"secret":"revoked"}""")
        val revoked = repo.status(session, key8)!!
        assertEquals(JitenStatusSnapshot(listOf(1), true, false), revoked)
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
        val session = connectA()
        val key = JitenKey(5, 0)
        transport.respond(200, jitenLookupBody(0, decks = listOf(9)))
        val live = repo.status(session, key)!!
        assertEquals(JitenStatusSnapshot(listOf(0), false, true, listOf(9)), live)
        assertEquals(listOf(9), cache.decks(session.owner, key))

        // Fallback refresh failure keeps cached decks as non-authoritative.
        transport.respond(503, """{}""")
        val fallback = repo.status(session, key)!!
        assertEquals(JitenStatusSnapshot(listOf(0), false, false, listOf(9)), fallback)
        val identity = JitenWordIdentity(12, "食べる", "たべる", "食べる")
        val identityKey = JitenKey(12, 0)
        seedResolved(session.owner, identity, identityKey)
        transport.respond(200, jitenLookupBatchBody(listOf(listOf(0)), listOf(listOf(9, 11))))
        val resolved = repo.resolveStatuses(session, listOf(identity)).getOrThrow()
        val snapshot = resolved.getValue(identity).snapshot
        assertEquals(JitenStatusSnapshot(listOf(0), false, true, listOf(9, 11)), snapshot)
        assertEquals(listOf(9, 11), cache.decks(session.owner, identityKey))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(1, decks = listOf(3)))
        val reviewed = repo.reviewWord(session, key, JitenReviewRating.GOOD).getOrThrow()!!
        assertEquals(JitenStatusSnapshot(listOf(1), false, true, listOf(3)), reviewed)
        assertEquals(listOf(3), cache.decks(session.owner, key))
        transport.respond(200, """{"success":true}""")
        transport.respond(503, """{}""")
        val reviewFallback = repo.reviewWord(session, key, JitenReviewRating.AGAIN).getOrThrow()!!
        assertEquals(JitenStatusSnapshot(listOf(1), false, false, listOf(3)), reviewFallback)
    }

    @Test
    fun `owner mismatch isolates cache across rotation and restart`() = runBlocking {
        val identity = JitenWordIdentity(1, "食べる", "たべる", "食べる")
        val key = JitenKey(1, 0)
        val sessionA = seedOwnerWithData(key, identity)
        val ownerA = sessionA.owner
        val sessionB = connectAs("ak_B")
        val ownerB = sessionB.owner
        assertNotEquals(ownerA, ownerB)
        // B sees none of A's cache; misses go to the network and fail empty.
        assertEmptyCacheView(repo, transport, sessionB, identity, key)
        val reloaded = JitenCache(cacheFile)
        assertFalse(reloaded.hasSynced(ownerA))
        assertFalse(reloaded.hasSynced(ownerB))
        assertNull(reloaded.resolved(ownerB, JitenCache.resolveKey(identity)))
        assertNull(reloaded.states(ownerB, key))
        assertNull(reloaded.storedFrequency(ownerB, key))

        // A fresh repository on the same cache file with B's saved key still
        // reads empty, never A's data.
        val transport2 = RecordingTransport()
        val restarted = JitenRepository(Prefs(ctx, TestSecretCodec()), JitenClient(transport2), JitenCache(cacheFile), clock = { now })
        val restartedSession = restarted.session()!!
        assertEquals(ownerB, restartedSession.owner)
        assertNotEquals(ownerA, restartedSession.owner)
        assertEmptyCacheView(restarted, transport2, restartedSession, identity, key)
    }

    @Test
    fun `restart with another account key reads empty without deleting previous owner cache`() = runBlocking {
        val identity = JitenWordIdentity(1, "食べる", "たべる", "食べる")
        val key = JitenKey(1, 0)
        val sessionA = seedOwnerWithData(key, identity)
        val ownerA = sessionA.owner
        assertTrue(cacheFile.exists())

        // Simulate a restart where prefs already hold B's key but the cache
        // file still belongs to A (no normal connect clearing happened).
        assertTrue(Prefs(ctx, TestSecretCodec()).replaceJitenAccount("ak_B", -1, ""))
        val transport2 = RecordingTransport()
        val restarted = JitenRepository(Prefs(ctx, TestSecretCodec()), JitenClient(transport2), JitenCache(cacheFile), clock = { now })
        val sessionB = restarted.session()!!
        val ownerB = sessionB.owner
        assertNotEquals(ownerA, ownerB)
        assertEmptyCacheView(restarted, transport2, sessionB, identity, key)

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
            val session = connectA()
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
            transport.respond(200, jitenLookupBody(3))
            val unchanged = repo.setStatusAction(session, key3, JitenStatusAction.MASTER).getOrThrow()
            assertEquals(JitenStatusUpdate(false, listOf(3), tracked = false), unchanged)
            assertEquals(callsBefore3 + 1, transport.calls.size)
            assertFalse(transport.calls.any { it.url.endsWith("/srs/set-vocabulary-state") })

            // MASTER on live [0] and UNMASTER on live [5] write then re-read.
            data class WriteCase(val key: JitenKey, val action: JitenStatusAction, val live: List<Int>, val fresh: List<Int>, val state: String)
            for (case in listOf(
                WriteCase(JitenKey(4, 0), JitenStatusAction.MASTER, listOf(0), listOf(5), "neverForget-add"),
                WriteCase(JitenKey(5, 0), JitenStatusAction.UNMASTER, listOf(5), listOf(5, 6), "neverForget-remove"),
            )) {
                transport.respond(200, jitenLookupBody(case.live))
                transport.respond(200, """{"success":true}""")
                transport.respond(200, jitenLookupBody(case.fresh))
                val update = repo.setStatusAction(session, case.key, case.action).getOrThrow()
                assertEquals(JitenStatusUpdate(true, case.fresh, tracked = false, authoritative = true), update)
                val writeCalls = transport.calls.takeLast(3)
                assertTrue(writeCalls.all { it.method == "POST" })
                assertTrue(writeCalls[0].url.endsWith("/reader/lookup-vocabulary"))
                assertTrue(writeCalls[1].url.endsWith("/srs/set-vocabulary-state"))
                assertTrue(writeCalls[1].body!!.contains(case.state))
                assertTrue(writeCalls[2].url.endsWith("/reader/lookup-vocabulary"))
            }

            // Set-state succeeds, read-back fails: applied with unknown states.
            val key6 = JitenKey(6, 0)
            transport.respond(200, jitenLookupBody(0))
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
            transport.respond(200, jitenLookupBody(0))
            transport.respond(500, """{}""")
            val writeFailed = repo.setStatusAction(session, key7, JitenStatusAction.MASTER)
            assertTrue(writeFailed.isFailure)
            assertEquals(listOf(0), cache.states(owner, key7))

            // Rotation during the set-state write: failure, stale fresh read
            // never lands in either account's cache.
            val key8 = JitenKey(8, 0)
            val writeGate = JitenGate()
            transport.respond(200, jitenLookupBody(0))
            transport.respondDelayed(200, """{"success":true}""", writeGate)
            transport.respond(200, jitenLookupBody(5))
            val actionJob = async(Dispatchers.Default) {
                repo.setStatusAction(session, key8, JitenStatusAction.MASTER)
            }
            withTimeout(5_000) { writeGate.entered.await() }
            connectAs("ak_B")
            writeGate.release()
            val rotated = withTimeout(5_000) { actionJob.await() }
            assertTrue(rotated.exceptionOrNull() is JitenAccountChangedException)
            val ownerB = repo.session()!!.owner
            assertNull(JitenCache(cacheFile).states(owner, JitenKey(8, 0)))
            assertNull(JitenCache(cacheFile).states(ownerB, JitenKey(8, 0)))
        }

    @Test
    fun `resolveResult keeps request failures while resolve stays silent and both cache matches`() = runBlocking {
        val session = connectA()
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
        transport.respond(200, jitenResolvedBody(999, "食べる", "たべる", 1))
        val mismatch = repo.resolveResult(session, identity)
        assertTrue(mismatch.isSuccess)
        assertNull(mismatch.getOrNull())
        transport.respond(200, jitenResolvedBody(123, "食べる", "たべる", 1))
        val key = repo.resolveResult(session, identity).getOrThrow()
        assertEquals(JitenKey(123, 1), key)
        assertEquals(key, cache.resolved(session.owner, JitenCache.resolveKey(identity)))
    }

    @Test
    fun `frequency returns null for a stale session without issuing a request`() = runBlocking {
        val session = connectA()
        repo.disconnect().getOrThrow()
        val callsBefore = transport.calls.size
        assertNull(repo.frequency(session, JitenKey(1, 0)))
        assertEquals(callsBefore, transport.calls.size)
    }

    @Test
    fun `deck change A to B back to A does not revive an old save token`() = runBlocking {
        val base = connectA()
        val (sessionA1, sessionA2) = aToBToA(base)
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
        val session = connectA()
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
        val setStateCallsBefore = stateWriteCalls()
        for (body in listOf(
            "{}",
            """{"result":[]}""",
            """{"result":[[99]]}""",
            """{"result":[[99]],"decks":[[]]}""",
        )) {
            val key = JitenKey(2, 0)
            val callsBefore = transport.calls.size
            transport.respond(200, body)
            val result = repo.setStatusAction(session, key, JitenStatusAction.MASTER)
            if (body.contains("\"decks\"")) {
                // Unknown state code is an unchanged result, never a write.
                val unchanged = result.getOrThrow()
                assertFalse(unchanged.applied)
                assertFalse(unchanged.authoritative)
                assertEquals(listOf(99), unchanged.states)
            } else {
                assertTrue("expected failure for $body", result.isFailure)
            }
            assertEquals(callsBefore + 1, transport.calls.size)
            assertEquals(setStateCallsBefore, stateWriteCalls())
        }

        // A valid empty inner row is an authoritative empty state and allows Master.
        val key3 = JitenKey(3, 0)
        transport.respond(200, jitenLookupBody(emptyList(), emptyList()))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(5))
        val applied = repo.setStatusAction(session, key3, JitenStatusAction.MASTER).getOrThrow()
        assertTrue(applied.applied)
        assertTrue(applied.authoritative)
        assertEquals(listOf(5), applied.states)
        assertEquals(setStateCallsBefore + 1, stateWriteCalls())
    }

    @Test
    fun `connect commits key and deck atomically and preserves old account on commit failure`() =
        runBlocking {
            val deckSession = seedAccount("ak_old", 9, "Mining", listOf(JitenKey(5, 0)))
            val oldOwner = deckSession.owner
            prefs.jitenCommitForTest = { false }
            transport.respond(200, jitenValidateBody())
            val failed = repo.connect("ak_new")
            prefs.jitenCommitForTest = null
            assertTrue(failed.exceptionOrNull() is JitenStorageException)
                        assertPrefsAccount("ak_old", 9, "Mining")
            assertEquals("ak_old", repo.session()!!.apiKey)
            assertTrue(repo.isDeckCurrent(deckSession))
            assertTrue(cache.isTracked(oldOwner, JitenKey(5, 0)))
            connectAs("ak_new")
                        assertPrefsAccount("ak_new")
            assertFalse(cache.isTracked(oldOwner, JitenKey(5, 0)))
        }

    @Test
    fun `disconnect storage failure preserves account deck and cache and reports failure`() =
        runBlocking {
            val session = seedAccount("ak_A", 9, "Mining", listOf(JitenKey(5, 0)))
            prefs.jitenCommitForTest = { false }
            val failed = repo.disconnect()
            prefs.jitenCommitForTest = null
            assertTrue(failed.exceptionOrNull() is JitenStorageException)
                        assertPrefsAccount("ak_A", 9, "Mining")
            assertTrue(repo.isAccountCurrent(session))
            assertTrue(repo.isDeckCurrent(session))
            assertTrue(cache.hasSynced(session.owner))
            assertTrue(repo.disconnect().isSuccess)
                        assertPrefsAccount("")
            assertFalse(repo.isAccountCurrent(session))
            assertFalse(cache.hasSynced(session.owner))
        }

    @Test
    fun `resolveStatuses batches misses and states while reusing cached resolutions`() = runBlocking {
        val session = seedAccount(tracked = listOf(JitenKey(123, 1)))
        val cachedIdentity = JitenWordIdentity(55, "猫", null, "猫")
        val cachedKey = JitenKey(55, 2)
        seedResolved(session.owner, cachedIdentity, cachedKey)
        val freshA = JitenWordIdentity(123, "食べる", "たべる", "食べた")
        val freshB = JitenWordIdentity(200, "飲む", "のむ", "飲んだ")
        val keyA = JitenKey(123, 1)
        val keyB = JitenKey(200, 0)
        val callsBefore = transport.calls.size
        transport.respond(
            200,
            jitenResolvedRowsBody(
                jitenResolvedRow(123, "食べる", "たべる", 1),
                jitenResolvedRow(200, "飲む", "のむ", 0),
            ),
        )
        transport.respond(200, jitenLookupBatchBody(listOf(listOf(55, 2), listOf(123, 1), listOf(200, 0))))
        val statuses = repo.resolveStatuses(
            session,
            listOf(cachedIdentity, freshA, freshB, freshA),
        ).getOrThrow()
        assertEquals(setOf(cachedIdentity, freshA, freshB), statuses.keys)
        assertEquals(
            mapOf(
                cachedIdentity to JitenResolvedStatus(cachedKey, JitenStatusSnapshot(listOf(55, 2), false, true)),
                freshA to JitenResolvedStatus(keyA, JitenStatusSnapshot(listOf(123, 1), true, true)),
                freshB to JitenResolvedStatus(keyB, JitenStatusSnapshot(listOf(200, 0), false, true)),
            ),
            statuses,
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
        assertEquals(cachedKey, cache.resolved(session.owner, JitenCache.resolveKey(cachedIdentity)))
        assertEquals(keyA, cache.resolved(session.owner, JitenCache.resolveKey(freshA)))
        assertEquals(keyB, cache.resolved(session.owner, JitenCache.resolveKey(freshB)))
        assertEquals(listOf(123, 1), cache.states(session.owner, keyA))
        assertEquals(listOf(200, 0), cache.states(session.owner, keyB))

        // Repeated call: cached resolutions skip the resolver and refresh states.
        val callsBeforeSecond = transport.calls.size
        transport.respond(200, jitenLookupBatchBody(listOf(listOf(5), listOf(6, 5), listOf(4))))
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
        val session = connectA()
        val rows = listOf(
            JitenWordIdentity(10, "あ", "あ", "あ") to jitenResolvedRow(99, "あ", "あ", 0),
            JitenWordIdentity(11, "い", "い", "い") to jitenResolvedRow(11, "違", "い", 0),
            JitenWordIdentity(12, "う", "う", "う") to jitenResolvedRow(12, "う", "違", 0),
            JitenWordIdentity(13, "え", "え", "え") to """{"word":"え","reading":"え","wordId":13}""",
            JitenWordIdentity(14, "お", "お", "お") to
                """{"word":"お","reading":"お","wordId":14,"readingIndex":-1}""",
            JitenWordIdentity(15, "か", "か", "か") to
                """{"word":"か","reading":"か","wordId":15,"readingIndex":256}""",
            JitenWordIdentity(16, "き", "き", "き") to jitenResolvedRow(16, "き", "き", 0),
            JitenWordIdentity(17, "く", null, "く") to jitenResolvedRow(17, "く", "", 255),
        )
        val validZero = rows[6].first
        val validNullReading = rows[7].first
        transport.respond(200, jitenResolvedRowsBody(*rows.map { it.second }.toTypedArray()))
        transport.respond(200, jitenLookupBatchBody(listOf(listOf(1), emptyList())))
        val statuses = repo.resolveStatuses(session, rows.map { it.first }).getOrThrow()
        assertEquals(setOf(validZero, validNullReading), statuses.keys)
        assertEquals(JitenKey(16, 0), statuses[validZero]!!.key)
        assertEquals(JitenKey(17, 255), statuses[validNullReading]!!.key)
        assertEquals(listOf<Int>(), statuses[validNullReading]!!.snapshot.states)
        val lookup = transport.last
        assertTrue(lookup.url.endsWith("/reader/lookup-vocabulary"))
        assertEquals("{\"words\":[[16,0],[17,255]]}", lookup.body)
        for ((identity, _) in rows.take(6)) {
            assertNull(cache.resolved(session.owner, JitenCache.resolveKey(identity)))
        }
        assertEquals(JitenKey(16, 0), cache.resolved(session.owner, JitenCache.resolveKey(validZero)))
        assertEquals(JitenKey(17, 255), cache.resolved(session.owner, JitenCache.resolveKey(validNullReading)))
        assertEquals(listOf(1), cache.states(session.owner, JitenKey(16, 0)))
    }

    @Test
    fun `resolveStatuses dedupes shared resolver pairs and reuses validated echo`() = runBlocking {
        val session = connectA()
        val first = JitenWordIdentity(123, "食べる", "たべる", "食べた")
        val second = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        val otherPack = JitenWordIdentity(999, "食べる", "たべる", "食べる")
        val callsBefore = transport.calls.size
        transport.respond(200, jitenResolvedRowsBody(jitenResolvedRow(123, "食べる", "たべる", 1)))
        transport.respond(200, jitenLookupBody(5))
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
        assertTrue(resolveBody.contains("\"pairs\":[{\"word\":\"食べる\",\"reading\":\"たべる\"}]"))
        assertEquals(1, Regex("\"word\":").findAll(resolveBody).count())
        val lookupCall = transport.calls[callsBefore + 1]
        assertTrue(lookupCall.url.endsWith("/reader/lookup-vocabulary"))
        assertEquals("{\"words\":[[123,1]]}", lookupCall.body)
        assertNull(cache.resolved(session.owner, JitenCache.resolveKey(otherPack)))
    }

    @Test
    fun `resolveStatuses chunks deduplicated resolver pairs`() = runBlocking {
        val session = connectA()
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
        val session = connectA()
        val key = JitenKey(4, 0)
        val liveGate = JitenGate()
        transport.respondDelayed(200, jitenLookupBody(0), liveGate)
        transport.respond(200, jitenLookupBody(0))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(5))
        val actionJob = async(Dispatchers.Default) {
            repo.setStatusAction(session, key, JitenStatusAction.MASTER)
        }
        withTimeout(5_000) { liveGate.entered.await() }

        val concurrent = repo.status(session, key)!!
        assertEquals(JitenStatusSnapshot(listOf(0), tracked = false, authoritative = true), concurrent)
        assertEquals(listOf(0), cache.states(session.owner, key))
        liveGate.release()
        val update = withTimeout(5_000) { actionJob.await() }.getOrThrow()
        assertTrue(update.applied)
        assertEquals(listOf(5), update.states)
        assertEquals(listOf(5), cache.states(session.owner, key))
        val setCall = transport.calls.single { it.url.endsWith("/srs/set-vocabulary-state") }
        assertTrue(setCall.body!!.contains("neverForget-add"))
    }

    @Test
    fun `setStatusAction refuses delayed live state when newer read cached terminal state`() = runBlocking {
        val session = connectA()
        val key = JitenKey(4, 0)
        val liveGate = JitenGate()
        transport.respondDelayed(200, jitenLookupBody(0), liveGate)
        transport.respond(200, jitenLookupBody(6))
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(5))
        val actionJob = async(Dispatchers.Default) {
            repo.setStatusAction(session, key, JitenStatusAction.MASTER)
        }
        withTimeout(5_000) { liveGate.entered.await() }

        val newer = repo.status(session, key)!!
        assertEquals(JitenStatusSnapshot(listOf(6), tracked = false, authoritative = true), newer)
        assertEquals(listOf(6), cache.states(session.owner, key))
        liveGate.release()
        val update = withTimeout(5_000) { actionJob.await() }.getOrThrow()
        assertFalse(update.applied)
        assertEquals(listOf(6), update.states)
        assertEquals(listOf(6), cache.states(session.owner, key))
        assertFalse(transport.calls.any { it.url.endsWith("/srs/set-vocabulary-state") })
    }

    @Test
    fun `in-flight pre-review batch lookup cannot overwrite review refresh`() = runBlocking {
        val session = connectA()
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        val key = JitenKey(123, 1)
        seedResolved(session.owner, identity, key)
        val lookupGate = JitenGate()
        transport.respondDelayed(200, jitenLookupBody(1, decks = listOf(3)), lookupGate)
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(5, decks = listOf(7)))
        val batchJob = async(Dispatchers.Default) {
            repo.resolveStatuses(session, listOf(identity))
        }
        withTimeout(5_000) { lookupGate.entered.await() }

        val review = repo.reviewWord(session, key, JitenReviewRating.GOOD).getOrThrow()!!
        assertEquals(JitenStatusSnapshot(listOf(5), tracked = false, authoritative = true, decks = listOf(7)), review)
        assertEquals(listOf(5), cache.states(session.owner, key))
        assertEquals(listOf(7), cache.decks(session.owner, key))
        lookupGate.release()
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
        val session = connectA()
        val callsBefore = transport.calls.size
        assertTrue(repo.resolveStatuses(session, emptyList()).getOrThrow().isEmpty())
        assertEquals(callsBefore, transport.calls.size)
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        repo.disconnect().getOrThrow()
        val callsAfterDisconnect = transport.calls.size
        assertTrue(repo.resolveStatuses(session, listOf(identity)).exceptionOrNull() is JitenAccountChangedException)
        assertTrue(repo.resolveStatuses(session, emptyList()).exceptionOrNull() is JitenAccountChangedException)
        assertTrue(repo.resolveStatus(session, identity).exceptionOrNull() is JitenAccountChangedException)
        assertEquals(callsAfterDisconnect, transport.calls.size)
    }

    @Test
    fun `resolveStatuses rotation during resolve or lookup fails and caches nothing`() = runBlocking {
        val identity = JitenWordIdentity(123, "食べる", "たべる", "食べる")
        val sessionA = connectA()
        val resolveGate = JitenGate()
        transport.respondDelayed(200, jitenResolvedRowsBody(jitenResolvedRow(123, "食べる", "たべる", 1)), resolveGate)
        val job = async(Dispatchers.Default) { repo.resolveStatuses(sessionA, listOf(identity)) }
        withTimeout(5_000) { resolveGate.entered.await() }
        connectAs("ak_B")
        resolveGate.release()
        val resolveRotated = withTimeout(5_000) { job.await() }
        assertTrue(resolveRotated.exceptionOrNull() is JitenAccountChangedException)
        val sessionB = repo.session()!!
        assertNull(cache.resolved(sessionA.owner, JitenCache.resolveKey(identity)))
        assertNull(cache.resolved(sessionB.owner, JitenCache.resolveKey(identity)))
        assertNull(cache.states(sessionB.owner, JitenKey(123, 1)))
        assertFalse(transport.calls.any { it.url.endsWith("/reader/lookup-vocabulary") })
        transport.respond(200, jitenResolvedRowsBody(jitenResolvedRow(321, "猫", "ねこ", 2)))
        val lookupGate = JitenGate()
        transport.respondDelayed(200, jitenLookupBatchBody(listOf(listOf(5))), lookupGate)
        val other = JitenWordIdentity(321, "猫", "ねこ", "猫")
        val job2 = async(Dispatchers.Default) { repo.resolveStatuses(sessionB, listOf(other)) }
        withTimeout(5_000) { lookupGate.entered.await() }
        connectAs("ak_C")
        lookupGate.release()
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
        val session = connectA()
        val identity = JitenWordIdentity(777, "行く", "いく", "行く")
        val key = JitenKey(777, 3)
        seedResolved(session.owner, identity, key)
        cache.putStates(session.owner, key, listOf(1))
        cache.replaceTracked(session.owner, listOf(key), now)
        transport.respond(503, """{"secret":"do-not-copy"}""")
        val fallback = repo.resolveStatuses(session, listOf(identity)).getOrThrow()
        val resolved = fallback.getValue(identity)
        assertEquals(key, resolved.key)
        assertEquals(JitenStatusSnapshot(listOf(1), tracked = true, authoritative = false), resolved.snapshot)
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
        val session = seedAccount(tracked = listOf(JitenKey(123, 1)))
        val key = JitenKey(123, 1)
        val callsBefore = transport.calls.size
        transport.respond(200, """{"success":true}""")
        transport.respond(200, jitenLookupBody(5))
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
        transport.respond(200, jitenLookupBody(1, 5))
        val second = repo.reviewWord(session, key, JitenReviewRating.AGAIN).getOrThrow()!!
        assertEquals(JitenStatusSnapshot(listOf(1, 5), tracked = true, authoritative = true), second)
        assertEquals(listOf(1, 5), cache.states(session.owner, key))
        val secondBody = transport.calls[callsBefore + 2].body!!
        assertTrue(secondBody.contains("\"rating\":1"))
        val secondRequestId = Regex("\"clientRequestId\":\"([^\"]+)\"")
            .find(secondBody)!!.groupValues[1]
        assertNotEquals(firstRequestId, secondRequestId)
        // Clear tracked membership so HARD/EASY also cover an untracked key.
        cache.replaceTracked(session.owner, emptyList(), now)
        for ((rating, value) in listOf(
            JitenReviewRating.HARD to 2,
            JitenReviewRating.EASY to 4,
        )) {
            val callsBeforeRating = transport.calls.size
            transport.respond(200, """{"success":true}""")
            transport.respond(200, jitenLookupBody(value))
            val ratingSnapshot = repo.reviewWord(session, key, rating).getOrThrow()!!
            assertEquals(JitenStatusSnapshot(listOf(value), tracked = false, authoritative = true), ratingSnapshot)
            val ratingCall = transport.calls[callsBeforeRating]
            assertEquals("POST", ratingCall.method)
            val ratingBody = ratingCall.body!!
            assertTrue(ratingBody, ratingBody.contains("\"rating\":$value"))
            assertTrue(ratingBody, ratingBody.contains("\"wordId\":123"))
            assertTrue(ratingBody, ratingBody.contains("\"readingIndex\":1"))
        }
    }

    @Test
    fun `reviewWord failure never reports success or touches cache`() = runBlocking {
        val session = connectA()
        val key = JitenKey(123, 1)
        cache.bindOwner(session.owner)
        cache.putStates(session.owner, key, listOf(1))
        for ((code, rating) in listOf(503 to JitenReviewRating.GOOD, 401 to JitenReviewRating.AGAIN)) {
            val callsBefore = transport.calls.size
            transport.respond(code, """{"secret":"do-not-copy"}""")
            val failed = repo.reviewWord(session, key, rating)
            val error = failed.exceptionOrNull() as JitenApiException
            assertEquals(code, error.statusCode)
            assertFalse(error.message!!.contains("do-not-copy"))
            assertEquals(callsBefore + 1, transport.calls.size)
            assertTrue(transport.calls.last().url.endsWith("/srs/review"))
            assertEquals(listOf(1), cache.states(session.owner, key))
        }
    }

    @Test
    fun `reviewWord read-back failure returns non-authoritative cached snapshot`() = runBlocking {
        val session = connectA()
        val key = JitenKey(123, 1)
        cache.bindOwner(session.owner)
        cache.putStates(session.owner, key, listOf(1))
        cache.replaceTracked(session.owner, listOf(key), now)
        transport.respond(200, """{"success":true}""")
        transport.respond(503, """{"secret":"do-not-copy"}""")
        val snapshot = repo.reviewWord(session, key, JitenReviewRating.GOOD).getOrThrow()!!
        assertEquals(JitenStatusSnapshot(listOf(1), tracked = true, authoritative = false), snapshot)
        assertEquals(listOf(1), cache.states(session.owner, key))
    }

    @Test
    fun `reviewWord stale session is a no-op and rotation during review fails`() = runBlocking {
        val key = JitenKey(123, 1)
        val stale = connectA()
        repo.disconnect().getOrThrow()
        val callsBefore = transport.calls.size
        val staleResult = repo.reviewWord(stale, key, JitenReviewRating.GOOD)
        assertTrue(staleResult.exceptionOrNull() is JitenAccountChangedException)
        assertEquals(callsBefore, transport.calls.size)
        val session = connectA()
        val reviewGate = JitenGate()
        transport.respondDelayed(200, """{"success":true}""", reviewGate)
        val job = async(Dispatchers.Default) { repo.reviewWord(session, key, JitenReviewRating.GOOD) }
        withTimeout(5_000) { reviewGate.entered.await() }
        connectAs("ak_B")
        reviewGate.release()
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
        val session = connectA()
        val lookupGate = JitenGate()
        transport.respond(200, """{"success":true}""")
        transport.respondDelayed(200, jitenLookupBody(5), lookupGate)
        val job = async(Dispatchers.Default) { repo.reviewWord(session, key, JitenReviewRating.GOOD) }
        withTimeout(5_000) { lookupGate.entered.await() }
        connectAs("ak_B")
        lookupGate.release()
        val rotated = withTimeout(5_000) { job.await() }
        assertTrue(rotated.exceptionOrNull() is JitenAccountChangedException)
        val sessionB = repo.session()!!
        assertNull(cache.states(session.owner, key))
        assertNull(JitenCache(cacheFile).states(session.owner, key))
        assertNull(JitenCache(cacheFile).states(sessionB.owner, key))
    }

    @Test
    fun `frequency uses fresh cache, stale fallback on failure, and refetches after ttl`() = runBlocking {
        val session = connectA()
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
