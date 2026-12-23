package com.playtranslate.jiten

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.Prefs
import com.playtranslate.TestSecretCodec
import com.playtranslate.security.SecretCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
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

    private fun lookupBody(vararg states: Int): String =
        """{"result":[[${states.joinToString(",")}]]}"""

    private fun trackedBody(vararg keys: JitenKey): String =
        keys.joinToString(",", "[", "]") { """{"wordId":${it.wordId},"readingIndex":${it.readingIndex}}""" }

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

    /**
     * A [Mutex] wrapper for deterministic lock contention tests: [lock]
     * starts the real acquisition in an undispatched child, so the callback
     * fires only after the acquisition has actually been entered and (when
     * contended) the waiter is suspended in the delegate lock.
     */
    private class ObservedMutex(
        private val delegate: Mutex = Mutex(),
    ) : Mutex by delegate {
        var onLockAttempt: (() -> Unit)? = null
        override suspend fun lock(owner: Any?) {
            coroutineScope {
                val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                    delegate.lock(owner)
                }
                onLockAttempt?.invoke()
                waiter.join()
            }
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
        assertEquals(1, repo.trackedCount())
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
        assertEquals(0, repo.trackedCount())
        assertEquals(0L, repo.lastSyncAt())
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
        assertEquals(2, repo.trackedCount())
        assertEquals(now, repo.lastSyncAt())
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
        assertEquals(0, repo.trackedCount())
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
    fun `addToDeck failed response after account or deck change reports account changed`() = runBlocking {
        val deck = JitenStudyDeck(7, "Mining", 2)
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_A").getOrThrow()
        val baseSession = repo.session()!!
        assertTrue(repo.selectDeck(baseSession, deck))
        val session = repo.session()!!

        // Deck changes while a failing add is in flight.
        val deckBase = CompletableDeferred<Unit>()
        val deckGate = SignalingGate(deckBase)
        transport.respondDelayed(503, """{}""", deckGate)
        val deckJob = async(Dispatchers.Default) { repo.addToDeck(session, JitenKey(1, 0), null) }
        withTimeout(5_000) { deckGate.awaited.await() }
        assertTrue(repo.selectDeck(session, JitenStudyDeck(8, "Other", 2)))
        deckBase.complete(Unit)
        val deckResult = withTimeout(5_000) { deckJob.await() }
        assertTrue(deckResult.exceptionOrNull() is JitenAccountChangedException)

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
        assertEquals(0, repo.trackedCount())
        assertEquals(0L, repo.lastSyncAt())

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
        assertEquals(0, restarted.trackedCount())
        assertEquals(0L, restarted.lastSyncAt())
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
        assertEquals(0, restarted.trackedCount())
        assertEquals(0L, restarted.lastSyncAt())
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
    fun `gated stale cache read cannot erase the new account's cache`() = runBlocking {
        val identityA = JitenWordIdentity(1, "食べる", "たべる", "食べる")
        val keyA = JitenKey(1, 0)
        val identityB = JitenWordIdentity(2, "飲む", "のむ", "飲む")
        val keyB = JitenKey(2, 0)
        val observedLock = ObservedMutex()
        repo.stateLock = observedLock

        transport.respond(200, """{"mastered":0}""")
        transport.respond(200, trackedBody(keyA))
        transport.respond(200, resolvedBody(1, "食べる", "たべる", 0))
        transport.respond(200, lookupBody(5))
        repo.connect("ak_A").getOrThrow()
        val sessionA = repo.session()!!
        val ownerA = sessionA.owner
        repo.syncKnown(sessionA).getOrThrow()
        assertEquals(keyA, repo.resolve(sessionA, identityA))
        assertEquals(listOf(5), repo.status(sessionA, keyA)!!.states)

        val paused = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val lockAttempt = CompletableDeferred<Unit>()
        cache.beforeRead = {
            runBlocking {
                paused.complete(Unit)
                release.await()
            }
        }

        var aJob: Deferred<JitenKey?>? = null
        var bJob: Deferred<JitenSession>? = null
        try {
            aJob = async(Dispatchers.Default) { repo.resolve(sessionA, identityA) }
            withTimeout(5_000) { paused.await() }
            cache.beforeRead = null
            observedLock.onLockAttempt = { lockAttempt.complete(Unit) }

            val validateBase = CompletableDeferred<Unit>()
            val validateGate = SignalingGate(validateBase)
            transport.respondDelayed(200, """{"mastered":0}""", validateGate)
            transport.respond(200, trackedBody(keyB))
            transport.respond(200, resolvedBody(2, "飲む", "のむ", 0))
            transport.respond(200, lookupBody(7))

            bJob = async(Dispatchers.Default) {
                repo.connect("ak_B").getOrThrow()
                val session = repo.session()!!
                repo.syncKnown(session).getOrThrow()
                val resolvedB = repo.resolve(session, identityB)!!
                repo.status(session, resolvedB)
                session
            }
            withTimeout(5_000) { validateGate.awaited.await() }
            validateBase.complete(Unit)
            // Drive B to the transition lock while A still holds it.
            withTimeout(5_000) { lockAttempt.await() }
            assertFalse(bJob.isCompleted)
            assertEquals("ak_A", prefs.jitenApiKey)
            assertTrue(cache.hasSynced(ownerA))
        } finally {
            cache.beforeRead = null
            observedLock.onLockAttempt = null
            release.complete(Unit)
        }

        val staleResult = withTimeout(5_000) { aJob.await() }
        val sessionB = withTimeout(5_000) { bJob.await() }
        val ownerB = sessionB.owner

        assertEquals(keyA, staleResult)
        assertFalse(repo.isAccountCurrent(sessionA))
        assertNull(staleResult?.takeIf { repo.isAccountCurrent(sessionA) })
        assertTrue(repo.isAccountCurrent(sessionB))
        assertEquals(1, repo.trackedCount())
        assertEquals(now, repo.lastSyncAt())

        assertTrue(cache.isTracked(ownerB, keyB))
        assertEquals(keyB, cache.resolved(ownerB, JitenCache.resolveKey(identityB)))
        assertEquals(listOf(7), cache.states(ownerB, keyB))
        assertFalse(cache.hasSynced(ownerA))

        val reloaded = JitenCache(cacheFile)
        assertTrue(reloaded.isTracked(ownerB, keyB))
        assertEquals(keyB, reloaded.resolved(ownerB, JitenCache.resolveKey(identityB)))
        assertEquals(listOf(7), reloaded.states(ownerB, keyB))
        assertFalse(reloaded.hasSynced(ownerA))
        assertNull(reloaded.resolved(ownerA, JitenCache.resolveKey(identityA)))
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
            assertEquals(listOf(5, 6), appliedUnmaster.states)
            assertTrue(transport.calls.takeLast(3)[1].body!!.contains("neverForget-remove"))

            // Set-state succeeds, read-back fails: applied with unknown states.
            val key6 = JitenKey(6, 0)
            transport.respond(200, lookupBody(0))
            transport.respond(200, """{"success":true}""")
            transport.respond(503, """{}""")
            val noReadBack = repo.setStatusAction(session, key6, JitenStatusAction.MASTER).getOrThrow()
            assertTrue(noReadBack.applied)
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
    fun `writes validate and enqueue under the state lock without holding it for the response`() =
        runBlocking {
            val deck = JitenStudyDeck(9, "Mining", 2)
            transport.respond(200, """{"mastered":0}""")
            repo.connect("ak_A").getOrThrow()
            val base = repo.session()!!
            assertTrue(repo.selectDeck(base, deck))
            val session = repo.session()!!

            // Save dispatch: request observed while locked, response awaited unlocked.
            val saveBase = CompletableDeferred<Unit>()
            val saveGate = SignalingGate(saveBase)
            var lockHeldAtSaveDispatch: Boolean? = null
            transport.respondDelayed(
                200,
                """{"success":true,"sentenceStored":null}""",
                saveGate,
            ) { lockHeldAtSaveDispatch = repo.stateLock.isLocked }
            val saveJob = async(Dispatchers.Default) {
                repo.addToDeck(session, JitenKey(1, 0), null)
            }
            withTimeout(5_000) { saveGate.awaited.await() }
            assertEquals(true, lockHeldAtSaveDispatch)
            assertNotNull(withTimeout(5_000) { repo.session() })
            assertFalse(saveBase.isCompleted)
            saveBase.complete(Unit)
            assertTrue(withTimeout(5_000) { saveJob.await() }.isSuccess)

            // Status write dispatch follows the same contract.
            val statusBase = CompletableDeferred<Unit>()
            val statusGate = SignalingGate(statusBase)
            var lockHeldAtStatusDispatch: Boolean? = null
            transport.respond(200, lookupBody(0))
            transport.respondDelayed(
                200,
                """{"success":true}""",
                statusGate,
            ) { lockHeldAtStatusDispatch = repo.stateLock.isLocked }
            transport.respond(200, lookupBody(5))
            val statusJob = async(Dispatchers.Default) {
                repo.setStatusAction(session, JitenKey(2, 0), JitenStatusAction.MASTER)
            }
            withTimeout(5_000) { statusGate.awaited.await() }
            assertEquals(true, lockHeldAtStatusDispatch)
            assertNotNull(withTimeout(5_000) { repo.session() })
            assertFalse(statusBase.isCompleted)
            statusBase.complete(Unit)
            val update = withTimeout(5_000) { statusJob.await() }.getOrThrow()
            assertTrue(update.applied)
            assertEquals(listOf(5), update.states)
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
        for (body in listOf("{}", """{"result":[]}""", """{"result":[[99]]}""")) {
            val key = JitenKey(2, 0)
            val callsBefore = transport.calls.size
            transport.respond(200, body)
            if (body.contains("99")) {
                // Unknown state code is an unchanged result, never a write.
                val unchanged = repo.setStatusAction(session, key, JitenStatusAction.MASTER)
                    .getOrThrow()
                assertFalse(unchanged.applied)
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
        transport.respond(200, """{"result":[[]]}""")
        transport.respond(200, """{"success":true}""")
        transport.respond(200, lookupBody(5))
        val applied = repo.setStatusAction(session, key3, JitenStatusAction.MASTER).getOrThrow()
        assertTrue(applied.applied)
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
