package com.playtranslate.jiten

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.playtranslate.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** Thrown when a token/session no longer denotes the current account/deck. */
class JitenBusyException : Exception()

/** Thrown when a Jiten write could not be persisted. */
class JitenStorageException : Exception()

/** Thrown when a Jiten account/deck changed underneath an operation. */
class JitenAccountChangedException : Exception()

/**
 * Account-safe facade over [Prefs], [JitenClient] and [JitenCache].
 *
 * Callers capture one [JitenSession] per complete UI operation and pass it to
 * every repository call. Every account/deck token check and every prefs/cache
 * commit happens under [stateLock]; network calls happen outside it. Cache
 * reads are owner-scoped and non-destructive; only validated write commits
 * call [JitenCache.bindOwner]. Owner-scoped cache data makes a crash/restart
 * mid-account-switch safe as well.
 */
class JitenRepository(
    private val prefs: Prefs,
    private val client: JitenClient,
    private val cache: JitenCache,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Test seam: production uses a plain [Mutex]; tests may install an
     *  observing wrapper to know when a transition lock attempt has begun. */
    @VisibleForTesting
    internal var stateLock: Mutex = Mutex()
    private val generation = AtomicLong(0)
    private val syncMutex = Mutex()

    val isConfigured: Boolean
        get() = prefs.jitenApiKey.isNotBlank()

    suspend fun session(): JitenSession? = stateLock.withLock { currentSessionLocked() }

    suspend fun isAccountCurrent(session: JitenSession): Boolean =
        stateLock.withLock { isAccountCurrentLocked(session) }

    suspend fun connect(apiKey: String): Result<Unit> {
        val candidate = apiKey.trim()
        if (candidate.isEmpty()) {
            return Result.failure(IllegalArgumentException("Jiten API key is required"))
        }
        val startGen = generation.get()
        val validated = runCatchingNonCancellation { client.validate(candidate) }
        if (validated.isFailure) return Result.failure(validated.exceptionOrNull()!!)

        return withContext(NonCancellable + Dispatchers.IO) {
            stateLock.withLock {
                if (generation.get() != startGen) {
                    return@withLock Result.failure(JitenAccountChangedException())
                }
                val previous = prefs.jitenApiKey
                if (!prefs.replaceJitenApiKey(candidate)) {
                    return@withLock Result.failure(JitenStorageException())
                }
                if (previous != candidate) {
                    prefs.jitenDeckId = -1
                    prefs.jitenDeckName = ""
                    withContext(Dispatchers.IO) { cache.clear() }
                }
                generation.incrementAndGet()
                Result.success(Unit)
            }
        }
    }

    suspend fun disconnect() {
        withContext(NonCancellable + Dispatchers.IO) {
            stateLock.withLock {
                generation.incrementAndGet()
                prefs.jitenApiKey = ""
                prefs.jitenDeckId = -1
                prefs.jitenDeckName = ""
                withContext(Dispatchers.IO) { cache.clear() }
            }
        }
    }

    suspend fun syncKnown(session: JitenSession): Result<Int> {
        val current = stateLock.withLock { isAccountCurrentLocked(session) }
        if (!current) return Result.failure(JitenAccountChangedException())
        if (!syncMutex.tryLock()) return Result.failure(JitenBusyException())
        try {
            val keysResult = runCatchingNonCancellation { client.fetchTrackedKeys(session.apiKey) }
            if (keysResult.isFailure) {
                return Result.failure(keysResult.exceptionOrNull()!!)
            }
            val keys = keysResult.getOrThrow()
            return stateLock.withLock {
                if (!isAccountCurrentLocked(session)) {
                    return@withLock Result.failure(JitenAccountChangedException())
                }
                withContext(Dispatchers.IO) {
                    cache.bindOwner(session.owner)
                    cache.replaceTracked(session.owner, keys, clock())
                }
                Result.success(keys.size)
            }
        } finally {
            syncMutex.unlock()
        }
    }

    suspend fun trackedCount(): Int = stateLock.withLock {
        val session = currentSessionLocked() ?: return@withLock 0
        withContext(Dispatchers.IO) { cache.trackedCount(session.owner) }
    }

    suspend fun lastSyncAt(): Long = stateLock.withLock {
        val session = currentSessionLocked() ?: return@withLock 0L
        withContext(Dispatchers.IO) { cache.lastSyncAt(session.owner) }
    }

    suspend fun selectDeck(session: JitenSession, deck: JitenStudyDeck): Boolean =
        stateLock.withLock {
            if (!isAccountCurrentLocked(session)) return@withLock false
            prefs.jitenDeckId = deck.userStudyDeckId
            prefs.jitenDeckName = deck.name
            true
        }

    suspend fun resolve(session: JitenSession, identity: JitenWordIdentity): JitenKey? =
        resolveResult(session, identity).getOrNull()

    /** Like [resolve] but keeps transport/API failures as a failed [Result],
     *  so write paths can distinguish them from an empty or mismatched
     *  response (success(null)). Account changes still throw
     *  [JitenAccountChangedException]. */
    suspend fun resolveResult(session: JitenSession, identity: JitenWordIdentity): Result<JitenKey?> {
        val cacheKey = JitenCache.resolveKey(identity)
        val cached = stateLock.withLock {
            if (!isAccountCurrentLocked(session)) throw JitenAccountChangedException()
            withContext(Dispatchers.IO) { cache.resolved(session.owner, cacheKey) }
        }
        if (cached != null) return Result.success(cached)

        val responseResult = runCatchingNonCancellation {
            client.resolveWord(session.apiKey, identity.word, identity.reading)
        }
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) throw JitenAccountChangedException()
            if (responseResult.isFailure) {
                return@withLock Result.failure(responseResult.exceptionOrNull()!!)
            }
            val item = responseResult.getOrNull() ?: return@withLock Result.success(null)
            if (item.wordId != identity.packId ||
                item.word != identity.word ||
                item.reading != (identity.reading ?: "")
            ) {
                return@withLock Result.success(null)
            }
            val key = JitenKey(item.wordId, item.readingIndex)
            withContext(Dispatchers.IO) {
                cache.bindOwner(session.owner)
                cache.putResolved(session.owner, cacheKey, key)
            }
            Result.success(key)
        }
    }

    suspend fun status(session: JitenSession, key: JitenKey): JitenStatusSnapshot? {
        val current = stateLock.withLock { isAccountCurrentLocked(session) }
        if (!current) return null
        val fetched = runCatchingNonCancellation {
            client.lookupKnownStates(session.apiKey, key)
        }.getOrNull()
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) return@withLock null
            withContext(Dispatchers.IO) {
                fun tracked() = cache.hasSynced(session.owner) && cache.isTracked(session.owner, key)
                if (fetched != null) {
                    cache.bindOwner(session.owner)
                    cache.putStates(session.owner, key, fetched)
                    JitenStatusSnapshot(fetched, tracked = tracked(), authoritative = true)
                } else {
                    JitenStatusSnapshot(
                        cache.states(session.owner, key),
                        tracked = tracked(),
                        authoritative = false,
                    )
                }
            }
        }
    }

    suspend fun frequency(session: JitenSession, key: JitenKey): JitenFrequency? {
        val fresh = stateLock.withLock {
            if (!isAccountCurrentLocked(session)) return@withLock null
            withContext(Dispatchers.IO) { cache.frequency(session.owner, key, clock()) }
        }
        if (fresh != null) {
            return JitenFrequency(JitenFrequencyEntry(fresh.rank, fresh.percentage))
        }
        val fetched = runCatchingNonCancellation { client.fetchFrequency(session.apiKey, key) }
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) return@withLock null
            withContext(Dispatchers.IO) {
                fetched.fold(
                    onSuccess = { f ->
                        cache.bindOwner(session.owner)
                        if (f.global.rank > 0) {
                            cache.putFrequency(
                                session.owner,
                                key,
                                JitenFrequencyCache(f.global.rank, f.global.percentage, clock()),
                            )
                        }
                        f
                    },
                    onFailure = {
                        cache.storedFrequency(session.owner, key)?.let {
                            JitenFrequency(JitenFrequencyEntry(it.rank, it.percentage))
                        }
                    },
                )
            }
        }
    }

    suspend fun setStatusAction(
        session: JitenSession,
        key: JitenKey,
        action: JitenStatusAction,
    ): Result<JitenStatusUpdate> {
        if (action == JitenStatusAction.NONE) {
            return Result.failure(IllegalArgumentException("no Jiten status action"))
        }
        val current = stateLock.withLock { isAccountCurrentLocked(session) }
        if (!current) return Result.failure(JitenAccountChangedException())

        val liveResult = runCatchingNonCancellation {
            client.lookupKnownStates(session.apiKey, key)
        }
        if (liveResult.isFailure) {
            return Result.failure(liveResult.exceptionOrNull()!!)
        }
        val live = liveResult.getOrThrow()

        var staleEarly = false
        var earlyUpdate: JitenStatusUpdate? = null
        stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                staleEarly = true
                return@withLock
            }
            withContext(Dispatchers.IO) {
                cache.bindOwner(session.owner)
                cache.putStates(session.owner, key, live)
                val allowed = jitenStatusAction(live)
                if (allowed != action) {
                    earlyUpdate = JitenStatusUpdate(
                        applied = false,
                        states = live,
                        tracked = cache.hasSynced(session.owner) && cache.isTracked(session.owner, key),
                    )
                }
            }
        }
        if (staleEarly) return Result.failure(JitenAccountChangedException())
        earlyUpdate?.let { return Result.success(it) }

        val state = if (action == JitenStatusAction.MASTER) "neverForget-add" else "neverForget-remove"
        val writeResult = runCatchingNonCancellation {
            client.setVocabularyState(session.apiKey, key, state)
        }
        if (writeResult.isFailure) {
            return Result.failure(writeResult.exceptionOrNull()!!)
        }

        val fresh = runCatchingNonCancellation {
            client.lookupKnownStates(session.apiKey, key)
        }.getOrNull()
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                return@withLock Result.failure(JitenAccountChangedException())
            }
            withContext(Dispatchers.IO) {
                cache.bindOwner(session.owner)
                if (fresh != null) {
                    cache.putStates(session.owner, key, fresh)
                } else {
                    cache.removeStates(session.owner, key)
                }
                Result.success(
                    JitenStatusUpdate(
                        applied = true,
                        states = fresh,
                        tracked = cache.hasSynced(session.owner) && cache.isTracked(session.owner, key),
                    ),
                )
            }
        }
    }

    suspend fun addToDeck(
        session: JitenSession,
        key: JitenKey,
        sentence: String?,
        source: String? = "PlayTranslate",
    ): Result<JitenAddDeckWordResponse> {
        val deckCurrent = stateLock.withLock { isDeckCurrentLocked(session) }
        if (!deckCurrent) return Result.failure(JitenAccountChangedException())
        val result = runCatchingNonCancellation {
            client.addDeckWord(session.apiKey, session.deckId, key, sentence, source)
        }
        return stateLock.withLock {
            if (!isDeckCurrentLocked(session)) {
                Result.failure(JitenAccountChangedException())
            } else {
                result
            }
        }
    }

    suspend fun studyDecks(session: JitenSession): Result<List<JitenStudyDeck>> {
        val current = stateLock.withLock { isAccountCurrentLocked(session) }
        if (!current) return Result.failure(JitenAccountChangedException())
        val fetched = runCatchingNonCancellation { client.fetchStudyDecks(session.apiKey) }
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                Result.failure(JitenAccountChangedException())
            } else {
                fetched
            }
        }
    }

    private fun currentSessionLocked(): JitenSession? {
        val key = prefs.jitenApiKey
        if (key.isBlank()) return null
        return JitenSession(
            generation = generation.get(),
            apiKey = key,
            owner = jitenAccountOwner(key),
            deckId = prefs.jitenDeckId,
        )
    }

    private fun isAccountCurrentLocked(session: JitenSession): Boolean =
        generation.get() == session.generation &&
            prefs.jitenApiKey == session.apiKey &&
            session.owner == jitenAccountOwner(session.apiKey)

    private fun isDeckCurrentLocked(session: JitenSession): Boolean =
        isAccountCurrentLocked(session) && prefs.jitenDeckId == session.deckId

    private suspend inline fun <T> runCatchingNonCancellation(
        crossinline block: suspend () -> T,
    ): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }

    companion object {
        @Volatile
        private var instance: JitenRepository? = null

        fun get(context: Context): JitenRepository {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val app = context.applicationContext ?: context
                val repo = JitenRepository(
                    prefs = Prefs(app),
                    client = JitenClient(OkHttpJitenTransport()),
                    cache = JitenCache(File(File(app.filesDir, "jiten"), "cache.json")),
                )
                instance = repo
                return repo
            }
        }
    }
}
