package com.playtranslate.jiten

import com.playtranslate.PtJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** Cached Jiten frequency for one word, with the wall time it was fetched. */
@Serializable
data class JitenFrequencyCache(
    val rank: Int,
    val percentage: Double,
    val fetchedAtMs: Long,
)

/**
 * Versioned local cache for Jiten data: synced tracked keys, resolved word
 * identities, known states and frequencies.
 *
 * One file holds one account's ([owner]) data. Every read is owner-scoped and
 * non-destructive: a read for another owner returns empty/null without
 * touching memory or deleting the file. [bindOwner] is the only destructive
 * ownership transition; writes require the bound owner to match and persist
 * atomically (best-effort, failures never throw).
 *
 * All access is synchronized on the instance. Reads latch the whole on-disk
 * file lazily on first access; a missing, malformed or older-schema file reads
 * as defaults.
 */
class JitenCache(
    private val file: File,
    private val json: Json = PtJson.lenient,
) {
    @Serializable
    private data class JitenCacheFile(
        val version: Int,
        val owner: String = "",
        val tracked: List<JitenKey> = emptyList(),
        val resolved: Map<String, JitenKey> = emptyMap(),
        val states: Map<String, List<Int>> = emptyMap(),
        val decks: Map<String, List<Int>> = emptyMap(),
        val frequencies: Map<String, JitenFrequencyCache> = emptyMap(),
        val lastSyncAt: Long = 0L,
    )

    private val lock = Any()
    private var loaded = false
    /** The bound account, or null while unbound (also after [clear]). */
    private var boundOwner: String? = null
    private var trackedSet: LinkedHashSet<JitenKey> = LinkedHashSet()
    private var resolvedMap: MutableMap<String, JitenKey> = HashMap()
    private var statesMap: MutableMap<JitenKey, List<Int>> = HashMap()
    private var decksMap: MutableMap<JitenKey, List<Int>> = HashMap()
    private var frequenciesMap: MutableMap<JitenKey, JitenFrequencyCache> = HashMap()
    private var lastSyncAt = 0L
    /** True when memory has changes not yet written to the cache file. */
    private var dirty = false

    // ── Owner lifecycle ────────────────────────────────────────────────
    /**
     * Bind this cache to [owner]. The only destructive ownership transition:
     * if the loaded/file owner differs, memory is reset, the new owner is
     * recorded and the old file is deleted. Same owner is a no-op (the data is
     * left intact).
     */
    fun bindOwner(owner: String) {
        val newOwner = owner.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            ensureLoadedLocked()
            if (boundOwner == newOwner) return
            resetLocked()
            boundOwner = newOwner
            deleteFileBestEffort()
        }
    }

    /** Reset memory and delete the cache file (account disconnect/switch). */
    fun clear() {
        synchronized(lock) {
            resetLocked()
            loaded = true
            deleteFileBestEffort()
        }
    }

    // ── Owner-scoped reads (non-destructive) ──────────────────────────
    fun hasSynced(owner: String): Boolean =
        withRead(owner, false) { lastSyncAt > 0L }

    fun lastSyncAt(owner: String): Long =
        withRead(owner, 0L) { lastSyncAt }

    /** Tracked count and last-sync time under one cache lock. */
    fun syncStats(owner: String): JitenSyncStats =
        withRead(owner, JitenSyncStats(0, 0L)) {
            JitenSyncStats(trackedSet.size, lastSyncAt)
        }

    fun trackedCount(owner: String): Int =
        withRead(owner, 0) { trackedSet.size }

    fun isTracked(owner: String, key: JitenKey): Boolean =
        withRead(owner, false) { key in trackedSet }

    fun resolved(owner: String, cacheKey: String): JitenKey? =
        withRead<JitenKey?>(owner, null) { resolvedMap[cacheKey] }

    fun states(owner: String, key: JitenKey): List<Int>? =
        withRead<List<Int>?>(owner, null) { statesMap[key] }

    fun decks(owner: String, key: JitenKey): List<Int>? =
        withRead<List<Int>?>(owner, null) { decksMap[key] }

    fun frequency(
        owner: String,
        key: JitenKey,
        nowMs: Long,
        ttlMs: Long = 7L * 24 * 60 * 60 * 1000,
    ): JitenFrequencyCache? = withRead<JitenFrequencyCache?>(owner, null) {
        val entry = frequenciesMap[key]
        if (entry != null && nowMs - entry.fetchedAtMs <= ttlMs) entry else null
    }

    fun storedFrequency(owner: String, key: JitenKey): JitenFrequencyCache? =
        withRead<JitenFrequencyCache?>(owner, null) { frequenciesMap[key] }

    // ── Owner-scoped writes ───────────────────────────────────────────
    fun replaceTracked(owner: String, keys: Collection<JitenKey>, nowMs: Long) =
        withWrite(owner) {
            trackedSet = LinkedHashSet(keys)
            lastSyncAt = nowMs
            true
        }

    fun putResolved(owner: String, cacheKey: String, key: JitenKey) =
        withWrite(owner) {
            val changed = resolvedMap[cacheKey] != key
            resolvedMap[cacheKey] = key
            changed
        }

    fun putResolvedAll(owner: String, entries: Map<String, JitenKey>) {
        putResolvedAndStates(owner, resolved = entries)
    }

    fun putStates(owner: String, key: JitenKey, states: List<Int>) =
        withWrite(owner) {
            val values = states.toList()
            val changed = statesMap[key] != values
            statesMap[key] = values
            changed
        }

    fun putStatesAndDecks(owner: String, key: JitenKey, states: List<Int>, decks: List<Int>) =
        withWrite(owner) {
            val stateValues = states.toList()
            val deckValues = decks.toList()
            var changed = false
            if (statesMap[key] != stateValues) {
                statesMap[key] = stateValues
                changed = true
            }
            if (decksMap[key] != deckValues) {
                decksMap[key] = deckValues
                changed = true
            }
            changed
        }

    fun putStatesAll(owner: String, entries: Map<JitenKey, List<Int>>) {
        putResolvedAndStates(owner, states = entries)
    }

    fun putDecks(owner: String, key: JitenKey, decks: List<Int>) =
        withWrite(owner) {
            val values = decks.toList()
            val changed = decksMap[key] != values
            decksMap[key] = values
            changed
        }

    /** Apply any number of resolved-key, state-cache and deck-membership
     *  updates as one owner-scoped mutation with at most one persistence
     *  attempt. */
    fun putResolvedAndStates(
        owner: String,
        resolved: Map<String, JitenKey> = emptyMap(),
        states: Map<JitenKey, List<Int>> = emptyMap(),
        decks: Map<JitenKey, List<Int>> = emptyMap(),
    ) = withWrite(owner) {
        var changed = false
        for ((cacheKey, key) in resolved) {
            if (resolvedMap[cacheKey] != key) {
                resolvedMap[cacheKey] = key
                changed = true
            }
        }
        for ((key, values) in states) {
            val copy = values.toList()
            if (statesMap[key] != copy) {
                statesMap[key] = copy
                changed = true
            }
        }
        for ((key, values) in decks) {
            val copy = values.toList()
            if (decksMap[key] != copy) {
                decksMap[key] = copy
                changed = true
            }
        }
        changed
    }

    fun removeStates(owner: String, key: JitenKey) =
        withWrite(owner) {
            statesMap.remove(key) != null
        }

    fun removeStatesAndDecks(owner: String, key: JitenKey) =
        withWrite(owner) {
            val statesRemoved = statesMap.remove(key) != null
            val decksRemoved = decksMap.remove(key) != null
            statesRemoved || decksRemoved
        }

    fun putFrequency(owner: String, key: JitenKey, frequency: JitenFrequencyCache) =
        withWrite(owner) {
            val changed = frequenciesMap[key] != frequency
            frequenciesMap[key] = frequency
            changed
        }

    // ── Internals ──────────────────────────────────────────────────────
    private inline fun <T> withRead(owner: String, fallback: T, block: () -> T): T =
        synchronized(lock) {
            ensureLoadedLocked()
            if (owner.isEmpty() || boundOwner != owner) fallback else block()
        }

    private fun withWrite(owner: String, block: () -> Boolean) {
        synchronized(lock) {
            ensureLoadedLocked()
            if (owner.isEmpty() || boundOwner != owner) return
            val changed = block()
            // Retry persistence when a previous attempt failed, even if this
            // write left memory unchanged.
            if (changed || dirty) {
                dirty = !persistLocked()
            }
        }
    }

    private fun resetLocked() {
        boundOwner = null
        trackedSet = LinkedHashSet()
        resolvedMap = HashMap()
        statesMap = HashMap()
        decksMap = HashMap()
        frequenciesMap = HashMap()
        lastSyncAt = 0L
        dirty = false
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        resetLocked()
        val dto = loadFileLocked() ?: return
        // Version 1 predates deck-membership caching; accept it and default
        // every word to no cached deck memberships.
        if (dto.version !in 1..CURRENT_VERSION) return
        boundOwner = dto.owner.takeIf { it.isNotEmpty() }
        trackedSet = LinkedHashSet(dto.tracked)
        resolvedMap = dto.resolved.toMutableMap()
        for ((token, values) in dto.states) {
            parseKey(token)?.let { statesMap[it] = values.toList() }
        }
        for ((token, values) in dto.decks) {
            parseKey(token)?.let { decksMap[it] = values.toList() }
        }
        for ((token, value) in dto.frequencies) {
            parseKey(token)?.let { frequenciesMap[it] = value }
        }
        lastSyncAt = dto.lastSyncAt
    }

    private fun loadFileLocked(): JitenCacheFile? {
        if (!file.isFile) return null
        val text = try {
            file.readText()
        } catch (_: Exception) {
            return null
        }
        return try {
            json.decodeFromString(JitenCacheFile.serializer(), text)
        } catch (_: Exception) {
            null
        }
    }

    private fun persistLocked(): Boolean {
        try {
            val dto = JitenCacheFile(
                version = CURRENT_VERSION,
                owner = boundOwner.orEmpty(),
                tracked = trackedSet.toList(),
                resolved = resolvedMap.toMap(),
                states = statesMap.entries.associate { (key, values) -> keyToken(key) to values },
                decks = decksMap.entries.associate { (key, values) -> keyToken(key) to values },
                frequencies = frequenciesMap.entries.associate { (key, value) -> keyToken(key) to value },
                lastSyncAt = lastSyncAt,
            )
            val text = json.encodeToString(JitenCacheFile.serializer(), dto)
            val target = file.absoluteFile
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent, "${target.name}.${System.nanoTime()}.tmp")
            var renamed = false
            try {
                tmp.writeText(text)
                // Rename is atomic on the same filesystem. If it fails, keep
                // the last good target untouched rather than clobbering it
                // with a non-atomic copy; the new state stays in memory.
                renamed = tmp.renameTo(target)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            return renamed
        } catch (_: Exception) {
            // Best-effort persistence: memory stays authoritative.
            return false
        }
    }

    private fun deleteFileBestEffort() {
        try {
            if (file.exists()) file.delete()
        } catch (_: Exception) {
            // Best-effort.
        }
    }

    companion object {
        private const val CURRENT_VERSION = 2

        /** Cache key for a Jiten resolver identity (the sent fields only; the
         *  display surface is not part of the resolved word). */
        fun resolveKey(identity: JitenWordIdentity): String =
            "${identity.packId}|${identity.word}|${identity.reading.orEmpty()}"

        private fun keyToken(key: JitenKey): String = "${key.wordId}:${key.readingIndex}"

        private fun parseKey(token: String): JitenKey? {
            val parts = token.split(':')
            if (parts.size != 2) return null
            val wordId = parts[0].toIntOrNull() ?: return null
            val readingIndex = parts[1].toIntOrNull() ?: return null
            return JitenKey(wordId, readingIndex)
        }
    }
}
