package com.playtranslate.jiten

import android.content.Context
import com.playtranslate.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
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
    private val stateLock = Mutex()
    private val generation = AtomicLong(0)
    private val deckRevision = AtomicLong(0)
    private val syncMutex = Mutex()
    private val _accountChanges = MutableStateFlow(0L)
    private val _deckChanges = MutableStateFlow(0L)
    /** Monotonic sequence for state lookups, guarded by [stateLock]. A state
     *  lookup may only publish its snapshot/cache update when its read
     *  sequence is newer than every already-applied read for that key, so a
     *  slow pre-review lookup cannot overwrite a review refresh. */
    private var stateReadSeq = 0L
    private val latestStateReadSeq = HashMap<JitenKey, Long>()
    /** Separate per-key mutation sequence: only account/session rotation or a
     *  newer mutation may invalidate a user action; a concurrent read must
     *  never cancel it. */
    private var stateMutationSeq = 0L
    private val latestStateMutationSeq = HashMap<JitenKey, Long>()

    /** Per-destination save gate: serializes the membership check through the
     *  POST for the same account, deck and resolved key. Different keys/decks
     *  use different mutexes. Guarded by [saveGateLock] only for the short map
     *  bookkeeping (never across network/stateLock waits). */
    private data class SaveGateKey(
        val owner: String,
        val deckId: Int,
        val key: JitenKey,
    )

    private class SaveGate(val mutex: Mutex = Mutex()) {
        var references: Int = 0
    }

    private val saveGateLock = Any()
    private val saveGates = HashMap<SaveGateKey, SaveGate>()

    private data class StateRead<T>(
        val readSeq: Long,
        val mutationSeq: Long,
        val value: T,
    )

    /** Emits the account generation after every account switch/disconnect so
     *  already-open pages can clear controls bound to the old session. */
    val accountChanges: StateFlow<Long> = _accountChanges.asStateFlow()

    /** Emits the deck revision after every successful deck selection so
     *  already-open pages can refresh controls gated on deck eligibility. */
    val deckChanges: StateFlow<Long> = _deckChanges.asStateFlow()

    val isConfigured: Boolean
        get() = prefs.jitenApiKey.isNotBlank()

    suspend fun session(): JitenSession? = stateLock.withLock { currentSessionLocked() }

    suspend fun isAccountCurrent(session: JitenSession): Boolean =
        stateLock.withLock { isAccountCurrentLocked(session) }

    suspend fun isDeckCurrent(session: JitenSession): Boolean =
        stateLock.withLock { isDeckCurrentLocked(session) }

    /** Current account generation without suspending: rendered Jiten actions
     *  are bound to it and validated against it before dispatch. */
    fun currentAccountGeneration(): Long = generation.get()

    /** Current deck revision without suspending, for Add-to-Jiten bindings. */
    fun currentDeckRevision(): Long = deckRevision.get()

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
                val sameAccount = previous == candidate
                val deckId = if (sameAccount) prefs.jitenDeckId else -1
                val deckName = if (sameAccount) prefs.jitenDeckName else ""
                val deckActive = sameAccount && prefs.jitenDeckIsActive
                // Key and deck change together so a crash can never publish
                // the new key with the previous account's deck.
                if (!prefs.replaceJitenAccount(candidate, deckId, deckName, deckActive)) {
                    return@withLock Result.failure(JitenStorageException())
                }
                if (!sameAccount) {
                    withContext(Dispatchers.IO) { cache.clear() }
                }
                generation.incrementAndGet()
                deckRevision.incrementAndGet()
                _accountChanges.value = generation.get()
                Result.success(Unit)
            }
        }
    }

    suspend fun disconnect(): Result<Unit> {
        return withContext(NonCancellable + Dispatchers.IO) {
            stateLock.withLock {
                // Persist removal first; a failed commit preserves the old
                // account, deck and cache rather than reporting disconnected.
                if (!prefs.replaceJitenAccount("", -1, "", false)) {
                    return@withLock Result.failure(JitenStorageException())
                }
                generation.incrementAndGet()
                deckRevision.incrementAndGet()
                _accountChanges.value = generation.get()
                withContext(Dispatchers.IO) { cache.clear() }
                Result.success(Unit)
            }
        }
    }

    suspend fun syncKnown(session: JitenSession): Result<Int> {
        val current = stateLock.withLock { isAccountCurrentLocked(session) }
        if (!current) return Result.failure(JitenAccountChangedException())
        if (!syncMutex.tryLock()) return Result.failure(JitenBusyException())
        try {
            val keysResult = dispatchIfLocked({ isAccountCurrentLocked(session) }) {
                client.fetchTrackedKeys(session.apiKey)
            }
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

    /** Tracked count and last-sync time read together for [session]; null once
     *  that session is no longer the current account. */
    suspend fun syncStats(session: JitenSession): JitenSyncStats? = stateLock.withLock {
        if (!isAccountCurrentLocked(session)) return@withLock null
        withContext(Dispatchers.IO) { cache.syncStats(session.owner) }
    }

    suspend fun selectDeck(session: JitenSession, deck: JitenStudyDeck): Boolean =
        stateLock.withLock {
            if (!isAccountCurrentLocked(session)) return@withLock false
            // Only active static word-list decks can receive saves.
            if (!deck.isActive || deck.deckType != 2) return@withLock false
            prefs.jitenDeckId = deck.userStudyDeckId
            prefs.jitenDeckName = deck.name
            prefs.jitenDeckIsActive = true
            deckRevision.incrementAndGet()
            _deckChanges.value = deckRevision.get()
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

        val responseResult = dispatchIfLocked({ isAccountCurrentLocked(session) }) {
            client.resolveWord(session.apiKey, identity.word, identity.reading)
        }
        if (responseResult.exceptionOrNull() is JitenAccountChangedException) {
            throw JitenAccountChangedException()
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
            // Zero is a real form index, not a fallback: require Jiten to
            // echo an explicit index in its 0..255 range before caching it.
            val readingIndex = item.readingIndex?.takeIf { it in 0..255 }
                ?: return@withLock Result.success(null)
            val key = JitenKey(item.wordId, readingIndex)
            withContext(Dispatchers.IO) {
                cache.bindOwner(session.owner)
                cache.putResolved(session.owner, cacheKey, key)
            }
            Result.success(key)
        }
    }

    suspend fun status(session: JitenSession, key: JitenKey): JitenStatusSnapshot? {
        val fetchedResult = dispatchStateRead(session) {
            client.lookupKnownStates(session.apiKey, key)
        }
        if (fetchedResult.exceptionOrNull() is JitenAccountChangedException) return null
        val fetchedPair = fetchedResult.getOrNull()
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) return@withLock null
            withContext(Dispatchers.IO) {
                fun tracked() = cache.hasSynced(session.owner) && cache.isTracked(session.owner, key)
                val fetched = fetchedPair?.value
                val seq = fetchedPair?.readSeq
                if (fetched != null && seq != null && seq > (latestStateReadSeq[key] ?: 0L)) {
                    cache.bindOwner(session.owner)
                    cache.putStatesAndDecks(session.owner, key, fetched.states, fetched.decks)
                    latestStateReadSeq[key] = seq
                    JitenStatusSnapshot(
                        fetched.states,
                        tracked = tracked(),
                        authoritative = true,
                        decks = fetched.decks,
                    )
                } else {
                    JitenStatusSnapshot(
                        cache.states(session.owner, key),
                        tracked = tracked(),
                        authoritative = false,
                        decks = cache.decks(session.owner, key).orEmpty(),
                    )
                }
            }
        }
    }

    /** Resolve [identity] and read its status through the batch path. */
    suspend fun resolveStatus(
        session: JitenSession,
        identity: JitenWordIdentity,
    ): Result<JitenResolvedStatus?> =
        resolveStatuses(session, listOf(identity)).map { it[identity] }

    /**
     * Resolve [identities] to Jiten keys using cached resolutions first, then
     * batch-resolving only the misses, and read their current states in one
     * batch. Resolver pairs are deduplicated by `(word, reading)` and sent in
     * chunks of at most [RESOLVE_PAIR_CHUNK_SIZE]; every matching identity
     * reuses the validated echo (pack id, word and reading echo, explicit
     * readingIndex in 0..255) before it is trusted or cached. Cache updates
     * happen under [stateLock] only while [session] is current, in one batch
     * mutation. A failed state read-back degrades to cached, non-authoritative
     * snapshots (matching [status]); an older in-flight state lookup cannot
     * overwrite a newer state operation for the same key; account rotation or
     * a resolver failure remains a failed result.
     */
    suspend fun resolveStatuses(
        session: JitenSession,
        identities: List<JitenWordIdentity>,
    ): Result<Map<JitenWordIdentity, JitenResolvedStatus>> {
        val unique = identities.distinct()
        var stale = false
        val resolved = LinkedHashMap<JitenWordIdentity, JitenKey>()
        stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                stale = true
                return@withLock
            }
            withContext(Dispatchers.IO) {
                for (identity in unique) {
                    cache.resolved(session.owner, JitenCache.resolveKey(identity))?.let {
                        resolved[identity] = it
                    }
                }
            }
        }
        if (stale) return Result.failure(JitenAccountChangedException())

        val missing = unique.filter { it !in resolved }
        val newlyResolved = LinkedHashMap<JitenWordIdentity, JitenKey>()
        if (missing.isNotEmpty()) {
            val requestPairs = missing
                .map { JitenResolvePair(it.word, it.reading ?: "") }
                .distinct()
            val echoed = ArrayList<JitenResolvedWord>()
            for (chunk in requestPairs.chunked(RESOLVE_PAIR_CHUNK_SIZE)) {
                val resolveResponse = dispatchIfLocked({ isAccountCurrentLocked(session) }) {
                    client.resolveWords(session.apiKey, chunk)
                }
                if (resolveResponse.isFailure) {
                    val error = resolveResponse.exceptionOrNull()!!
                    return stateLock.withLock {
                        if (!isAccountCurrentLocked(session) || error is JitenAccountChangedException) {
                            Result.failure(JitenAccountChangedException())
                        } else {
                            Result.failure(error)
                        }
                    }
                }
                echoed += resolveResponse.getOrThrow()
            }
            for (identity in missing) {
                // Resolver output may contain one echo for several identities
                // that share the same (word, reading) pair; validate and reuse
                // it for each identity instead of consuming it once.
                val readingIndex = echoed.firstNotNullOfOrNull { row ->
                    if (row.wordId == identity.packId &&
                        row.word == identity.word &&
                        row.reading == (identity.reading ?: "")
                    ) {
                        // Zero is a real form index, not a fallback: require an
                        // explicit in-range index before trusting or caching.
                        row.readingIndex?.takeIf { it in 0..255 }
                    } else {
                        null
                    }
                } ?: continue
                newlyResolved[identity] = JitenKey(identity.packId, readingIndex)
            }
        }
        resolved.putAll(newlyResolved)

        val uniqueKeys = unique.mapNotNull { resolved[it] }.distinct()
        var fetchedRows: List<JitenLookupRow>? = null
        var fetchedSeq: Long = 0L
        if (uniqueKeys.isNotEmpty()) {
            val statesResponse = dispatchStateRead(session) {
                client.lookupKnownStatesBatch(session.apiKey, uniqueKeys)
            }
            if (statesResponse.isSuccess) {
                val read = statesResponse.getOrThrow()
                fetchedSeq = read.readSeq
                fetchedRows = read.value
            } else if (statesResponse.exceptionOrNull() is JitenAccountChangedException) {
                return Result.failure(JitenAccountChangedException())
            }
        }

        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                return@withLock Result.failure(JitenAccountChangedException())
            }
            withContext(Dispatchers.IO) {
                val fetched = fetchedRows
                val resolvedWrites = LinkedHashMap<String, JitenKey>()
                for ((identity, key) in newlyResolved) {
                    resolvedWrites[JitenCache.resolveKey(identity)] = key
                }
                val stateWrites = LinkedHashMap<JitenKey, List<Int>>()
                val deckWrites = LinkedHashMap<JitenKey, List<Int>>()
                if (fetched != null) {
                    uniqueKeys.forEachIndexed { index, key ->
                        if (fetchedSeq > (latestStateReadSeq[key] ?: 0L)) {
                            stateWrites[key] = fetched[index].states
                            deckWrites[key] = fetched[index].decks
                        }
                    }
                }
                if (resolvedWrites.isNotEmpty() || stateWrites.isNotEmpty()) {
                    cache.bindOwner(session.owner)
                    cache.putResolvedAndStates(
                        session.owner,
                        resolved = resolvedWrites,
                        states = stateWrites,
                        decks = deckWrites,
                    )
                }
                for (key in stateWrites.keys) {
                    latestStateReadSeq[key] = fetchedSeq
                }
                val hasSynced = cache.hasSynced(session.owner)
                val result = LinkedHashMap<JitenWordIdentity, JitenResolvedStatus>()
                for (identity in unique) {
                    val key = resolved[identity] ?: continue
                    val tracked = hasSynced && cache.isTracked(session.owner, key)
                    val fresh = stateWrites[key]
                    val snapshot = if (fresh != null) {
                        JitenStatusSnapshot(
                            fresh,
                            tracked = tracked,
                            authoritative = true,
                            decks = deckWrites[key].orEmpty(),
                        )
                    } else {
                        JitenStatusSnapshot(
                            states = cache.states(session.owner, key),
                            tracked = tracked,
                            authoritative = false,
                            decks = cache.decks(session.owner, key).orEmpty(),
                        )
                    }
                    result[identity] = JitenResolvedStatus(key, snapshot)
                }
                Result.success(result)
            }
        }
    }

    suspend fun frequency(session: JitenSession, key: JitenKey): JitenFrequency? = coroutineScope {
        var stale = false
        var fresh: JitenFrequencyCache? = null
        var request: Deferred<Result<JitenFrequency>>? = null
        stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                stale = true
                return@withLock
            }
            val cached = withContext(Dispatchers.IO) { cache.frequency(session.owner, key, clock()) }
            fresh = cached
            if (cached == null) {
                request = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatchingNonCancellation { client.fetchFrequency(session.apiKey, key) }
                }
            }
        }
        // A stale token is not a cache miss: return before dispatching anything.
        if (stale) return@coroutineScope null
        val cached = fresh
        if (cached != null) {
            return@coroutineScope JitenFrequency(JitenFrequencyEntry(cached.rank, cached.percentage))
        }
        val fetched = request!!.await()
        stateLock.withLock {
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

        val liveResult = dispatchStateRead(session, mutationKey = key) {
            client.lookupKnownStates(session.apiKey, key)
        }
        if (liveResult.isFailure) {
            return Result.failure(liveResult.exceptionOrNull()!!)
        }
        val liveRead = liveResult.getOrThrow()
        val liveSeq = liveRead.readSeq
        val live = liveRead.value

        var staleEarly = false
        var earlyUpdate: JitenStatusUpdate? = null
        var invalidatedUpdate: JitenStatusUpdate? = null
        stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                staleEarly = true
                return@withLock
            }
            withContext(Dispatchers.IO) {
                val tracked = { cache.hasSynced(session.owner) && cache.isTracked(session.owner, key) }
                // A newer mutation (e.g. a review) invalidates this action; a
                // newer read only owns cache publication order and must not
                // cancel a still-eligible user action.
                if ((latestStateMutationSeq[key] ?: 0L) != liveRead.mutationSeq) {
                    invalidatedUpdate = JitenStatusUpdate(
                        applied = false,
                        states = cache.states(session.owner, key),
                        tracked = tracked(),
                        decks = cache.decks(session.owner, key).orEmpty(),
                        authoritative = false,
                    )
                    return@withContext
                }
                val published = liveSeq > (latestStateReadSeq[key] ?: 0L)
                if (published) {
                    cache.bindOwner(session.owner)
                    cache.putStatesAndDecks(session.owner, key, live.states, live.decks)
                    latestStateReadSeq[key] = liveSeq
                }
                // A newer read may have published a different state while this
                // lookup was in flight. Validate eligibility against that newer
                // cached state rather than authorizing a write from the older
                // lookup; with the same cached state the action still proceeds.
                val effectiveStates = if (published) live.states else cache.states(session.owner, key)
                val effectiveDecks =
                    if (published) live.decks else cache.decks(session.owner, key).orEmpty()
                if (effectiveStates == null) {
                    earlyUpdate = JitenStatusUpdate(
                        applied = false,
                        states = null,
                        tracked = tracked(),
                        decks = effectiveDecks,
                        authoritative = false,
                    )
                } else {
                    val allowed = jitenStatusAction(effectiveStates)
                    if (allowed != action) {
                        earlyUpdate = JitenStatusUpdate(
                            applied = false,
                            states = effectiveStates,
                            tracked = tracked(),
                            decks = effectiveDecks,
                            authoritative = false,
                        )
                    }
                }
            }
        }
        if (staleEarly) return Result.failure(JitenAccountChangedException())
        invalidatedUpdate?.let { return Result.success(it) }
        earlyUpdate?.let { return Result.success(it) }

        val state = if (action == JitenStatusAction.MASTER) "neverForget-add" else "neverForget-remove"
        // Validation and request enqueue are one guarded step under the state
        // lock; the response is awaited without holding it.
        val writeResult = dispatchIfLocked({ isAccountCurrentLocked(session) }) {
            client.setVocabularyState(session.apiKey, key, state)
        }
        if (writeResult.isFailure) {
            return Result.failure(writeResult.exceptionOrNull()!!)
        }
        // The write may have changed server state; invalidate older in-flight
        // state reads before dispatching the required re-read.
        var invalidationSeq = 0L
        stateLock.withLock {
            if (isAccountCurrentLocked(session)) {
                invalidationSeq = ++stateReadSeq
                latestStateReadSeq[key] = invalidationSeq
                latestStateMutationSeq[key] = ++stateMutationSeq
            }
        }

        val freshResult = dispatchStateRead(session) {
            client.lookupKnownStates(session.apiKey, key)
        }
        if (freshResult.exceptionOrNull() is JitenAccountChangedException) {
            return Result.failure(JitenAccountChangedException())
        }
        val freshPair = freshResult.getOrNull()
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                return@withLock Result.failure(JitenAccountChangedException())
            }
            withContext(Dispatchers.IO) {
                val effectiveFresh = freshPair?.takeIf { it.readSeq > (latestStateReadSeq[key] ?: 0L) }
                if (effectiveFresh != null) {
                    cache.bindOwner(session.owner)
                    cache.putStatesAndDecks(
                        session.owner,
                        key,
                        effectiveFresh.value.states,
                        effectiveFresh.value.decks,
                    )
                    latestStateReadSeq[key] = effectiveFresh.readSeq
                } else if (freshPair == null &&
                    invalidationSeq > 0L &&
                    (latestStateReadSeq[key] ?: 0L) <= invalidationSeq
                ) {
                    cache.bindOwner(session.owner)
                    cache.removeStatesAndDecks(session.owner, key)
                }
                val states = when {
                    effectiveFresh != null -> effectiveFresh.value.states
                    freshPair != null -> cache.states(session.owner, key)
                    else -> null
                }
                val decks = when {
                    effectiveFresh != null -> effectiveFresh.value.decks
                    freshPair != null -> cache.decks(session.owner, key).orEmpty()
                    else -> emptyList()
                }
                Result.success(
                    JitenStatusUpdate(
                        applied = true,
                        states = states,
                        tracked = cache.hasSynced(session.owner) && cache.isTracked(session.owner, key),
                        decks = decks,
                        authoritative = effectiveFresh != null,
                    ),
                )
            }
        }
    }

    /**
     * Submit one FSRS review for [key] using a fresh UUID
     * clientRequestId, then refresh the word's live state into the cache.
     * A stale session is rejected without sending the review; a failed review
     * request is a failure and never reports success. If the review succeeds
     * but the read-back fails while the session is still current, returns
     * success with a non-authoritative snapshot from cache (matching [status]);
     * if the session rotated while awaiting the read-back, returns failure.
     */
    suspend fun reviewWord(
        session: JitenSession,
        key: JitenKey,
        rating: JitenReviewRating,
    ): Result<JitenStatusSnapshot?> {
        val clientRequestId = UUID.randomUUID().toString()
        val reviewResult = dispatchIfLocked({ isAccountCurrentLocked(session) }) {
            client.reviewWord(session.apiKey, key, rating, clientRequestId)
        }
        if (reviewResult.isFailure) {
            val error = reviewResult.exceptionOrNull()!!
            return stateLock.withLock {
                if (!isAccountCurrentLocked(session) || error is JitenAccountChangedException) {
                    Result.failure(JitenAccountChangedException())
                } else {
                    Result.failure(error)
                }
            }
        }
        val invalidated = stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                false
            } else {
                // The review may change server state; older in-flight state
                // lookups must not overwrite the refresh that follows, and any
                // concurrent user status action is invalidated.
                latestStateReadSeq[key] = ++stateReadSeq
                latestStateMutationSeq[key] = ++stateMutationSeq
                true
            }
        }
        if (!invalidated) return Result.failure(JitenAccountChangedException())

        val freshResult = dispatchStateRead(session) {
            client.lookupKnownStates(session.apiKey, key)
        }
        if (freshResult.exceptionOrNull() is JitenAccountChangedException) {
            return Result.failure(JitenAccountChangedException())
        }
        val freshPair = freshResult.getOrNull()
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                return@withLock Result.failure(JitenAccountChangedException())
            }
            withContext(Dispatchers.IO) {
                val effectiveFresh = freshPair?.takeIf { it.readSeq > (latestStateReadSeq[key] ?: 0L) }
                if (effectiveFresh != null) {
                    cache.bindOwner(session.owner)
                    cache.putStatesAndDecks(
                        session.owner,
                        key,
                        effectiveFresh.value.states,
                        effectiveFresh.value.decks,
                    )
                    latestStateReadSeq[key] = effectiveFresh.readSeq
                }
                val tracked = cache.hasSynced(session.owner) && cache.isTracked(session.owner, key)
                val snapshot = if (effectiveFresh != null) {
                    JitenStatusSnapshot(
                        effectiveFresh.value.states,
                        tracked = tracked,
                        authoritative = true,
                        decks = effectiveFresh.value.decks,
                    )
                } else {
                    JitenStatusSnapshot(
                        states = cache.states(session.owner, key),
                        tracked = tracked,
                        authoritative = false,
                        decks = cache.decks(session.owner, key).orEmpty(),
                    )
                }
                Result.success<JitenStatusSnapshot?>(snapshot)
            }
        }
    }

    suspend fun addToDeck(
        session: JitenSession,
        key: JitenKey,
        sentence: String?,
        source: String? = "PlayTranslate",
    ): Result<JitenAddDeckWordResponse> {
        // Deck revision ensures A -> B -> A cannot revive an old save token.
        val result = dispatchIfLocked({ isDeckCurrentLocked(session) }) {
            client.addDeckWord(session.apiKey, session.deckId, key, sentence, source)
        }
        // Dispatch validated the deck token. Once accepted, a same-account
        // deck switch must not discard the server's success; only an account
        // change invalidates the session before publishing the outcome.
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                Result.failure(JitenAccountChangedException())
            } else {
                result
            }
        }
    }

    /** Serialize save operations for one account, destination deck and
     *  resolved key. The map entry is removed once the last waiter leaves. */
    suspend fun <T> withSaveLock(
        session: JitenSession,
        key: JitenKey,
        block: suspend () -> T,
    ): T {
        val gateKey = SaveGateKey(session.owner, session.deckId, key)
        val gate = synchronized(saveGateLock) {
            val entry = saveGates.getOrPut(gateKey) { SaveGate() }
            entry.references++
            entry
        }
        try {
            return gate.mutex.withLock { block() }
        } finally {
            synchronized(saveGateLock) {
                gate.references--
                if (gate.references == 0 && saveGates[gateKey] === gate) {
                    saveGates.remove(gateKey)
                }
            }
        }
    }

    /** Whether [session] still names the live account and deck binding
     *  (independent of the cached active flag). */
    suspend fun isDeckBindingCurrent(session: JitenSession): Boolean =
        stateLock.withLock { isDeckBindingCurrentLocked(session) }

    /** Invalidate only [deckId]'s cached active state when the full account
     *  and deck binding is still current. Never affects another account,
     *  deck, or a later binding of the same deck id (A -> B -> A). */
    suspend fun invalidateDeckIfCurrent(session: JitenSession, deckId: Int): Boolean =
        stateLock.withLock {
            if (!isDeckBindingCurrentLocked(session) || session.deckId != deckId) {
                return@withLock false
            }
            prefs.jitenDeckIsActive = false
            deckRevision.incrementAndGet()
            _deckChanges.value = deckRevision.get()
            true
        }

    /** Fresh, uncached check whether [key] already belongs to the session's
     *  destination deck, independent of deck activity. Fails when the
     *  account/deck binding rotates while the request is in flight. */
    suspend fun deckContainsWord(session: JitenSession, key: JitenKey): Result<Boolean> {
        val deckId = session.deckId
        if (deckId < 0) return Result.success(false)
        val fetched = dispatchIfLocked({ isDeckBindingCurrentLocked(session) }) {
            client.fetchDeckWordKeys(session.apiKey, deckId)
        }
        return stateLock.withLock {
            if (!isDeckBindingCurrentLocked(session)) {
                Result.failure(JitenAccountChangedException())
            } else {
                fetched.map { keys -> key in keys }
            }
        }
    }

    suspend fun studyDecks(session: JitenSession): Result<List<JitenStudyDeck>> {
        val fetched = dispatchIfLocked({ isAccountCurrentLocked(session) }) {
            client.fetchStudyDecks(session.apiKey)
        }
        return stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                Result.failure(JitenAccountChangedException())
            } else {
                // Only refresh the selection that initiated this fetch: a
                // delayed response for an older deck revision (A -> B -> A)
                // must not overwrite the newer binding's active flag.
                if (fetched.isSuccess && isDeckBindingCurrentLocked(session)) {
                    val currentId = prefs.jitenDeckId
                    if (currentId >= 0) {
                        val listed = fetched.getOrThrow()
                            .firstOrNull { it.userStudyDeckId == currentId }
                        val active = listed != null &&
                            listed.deckType == 2 &&
                            listed.isActive
                        if (prefs.jitenDeckIsActive != active) {
                            prefs.jitenDeckIsActive = active
                            deckRevision.incrementAndGet()
                            _deckChanges.value = deckRevision.get()
                        }
                    }
                }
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
            deckRevision = deckRevision.get(),
        )
    }

    private fun isAccountCurrentLocked(session: JitenSession): Boolean =
        generation.get() == session.generation &&
            prefs.jitenApiKey == session.apiKey &&
            session.owner == jitenAccountOwner(session.apiKey)

    private fun isDeckBindingCurrentLocked(session: JitenSession): Boolean =
        isAccountCurrentLocked(session) &&
            prefs.jitenDeckId == session.deckId &&
            deckRevision.get() == session.deckRevision

    private fun isDeckCurrentLocked(session: JitenSession): Boolean =
        isDeckBindingCurrentLocked(session) && prefs.jitenDeckIsActive

    /**
     * Run [request] only when [isCurrent] still holds under [stateLock], and
     * start it inside that same lock (undispatched, so the request is enqueued
     * before the lock releases), then await its response outside the lock.
     * A stale token yields [JitenAccountChangedException] without dispatch.
     */
    private suspend fun <T> dispatchIfLocked(
        isCurrent: () -> Boolean,
        request: suspend () -> T,
    ): Result<T> = coroutineScope {
        var stale = false
        val deferred: Deferred<Result<T>>? = stateLock.withLock {
            if (!isCurrent()) {
                stale = true
                null
            } else {
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatchingNonCancellation { request() }
                }
            }
        }
        if (stale || deferred == null) {
            Result.failure(JitenAccountChangedException())
        } else {
            deferred.await()
        }
    }

    /**
     * Like [dispatchIfLocked] for state reads: also allocates the next state
     * read sequence under [stateLock]. When [mutationKey] is set, captures that
     * key's mutation sequence at dispatch too, so a user action can later tell
     * whether a newer mutation (not merely another read) invalidated it.
     */
    private suspend fun <T> dispatchStateRead(
        session: JitenSession,
        mutationKey: JitenKey? = null,
        request: suspend () -> T,
    ): Result<StateRead<T>> = coroutineScope {
        var stale = false
        var seq = 0L
        var mutationSeq = 0L
        val deferred: Deferred<Result<T>>? = stateLock.withLock {
            if (!isAccountCurrentLocked(session)) {
                stale = true
                null
            } else {
                seq = ++stateReadSeq
                if (mutationKey != null) {
                    mutationSeq = latestStateMutationSeq[mutationKey] ?: 0L
                }
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatchingNonCancellation { request() }
                }
            }
        }
        if (stale || deferred == null) {
            Result.failure(JitenAccountChangedException())
        } else {
            deferred.await().map { StateRead(seq, mutationSeq, it) }
        }
    }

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
        /** Conservative batch size for `resolve-words` (API limit is higher). */
        private const val RESOLVE_PAIR_CHUNK_SIZE = 500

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
