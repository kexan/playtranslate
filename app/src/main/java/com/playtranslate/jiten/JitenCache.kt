package com.playtranslate.jiten

import androidx.annotation.VisibleForTesting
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
        val frequencies: Map<String, JitenFrequencyCache> = emptyMap(),
        val lastSyncAt: Long = 0L,
    )

    /** Test seam: runs at the start of every read method, before taking the
     *  cache lock, so gated concurrency tests can pause a read mid-flight. */
    @VisibleForTesting
    internal var beforeRead: (() -> Unit)? = null

    private val lock = Any()
    private var loaded = false
    /** The bound account, or null while unbound (also after [clear]). */
    private var boundOwner: String? = null
    private var trackedSet: LinkedHashSet<JitenKey> = LinkedHashSet()
    private var resolvedMap: MutableMap<String, JitenKey> = HashMap()
    private var statesMap: MutableMap<JitenKey, List<Int>> = HashMap()
    private var frequenciesMap: MutableMap<JitenKey, JitenFrequencyCache> = HashMap()
    private var lastSyncAt = 0L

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

    fun trackedKeys(owner: String): Set<JitenKey> =
        withRead(owner, emptySet<JitenKey>()) { trackedSet.toSet() }

    fun trackedCount(owner: String): Int =
        withRead(owner, 0) { trackedSet.size }

    fun isTracked(owner: String, key: JitenKey): Boolean =
        withRead(owner, false) { key in trackedSet }

    fun resolved(owner: String, cacheKey: String): JitenKey? =
        withRead<JitenKey?>(owner, null) { resolvedMap[cacheKey] }

    fun states(owner: String, key: JitenKey): List<Int>? =
        withRead<List<Int>?>(owner, null) { statesMap[key] }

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
        }

    fun setTracked(owner: String, key: JitenKey, tracked: Boolean) =
        withWrite(owner) {
            if (tracked) trackedSet.add(key) else trackedSet.remove(key)
        }

    fun putResolved(owner: String, cacheKey: String, key: JitenKey) =
        withWrite(owner) {
            resolvedMap[cacheKey] = key
        }

    fun putStates(owner: String, key: JitenKey, states: List<Int>) =
        withWrite(owner) {
            statesMap[key] = states.toList()
        }

    fun removeStates(owner: String, key: JitenKey) =
        withWrite(owner) {
            statesMap.remove(key)
        }

    fun putFrequency(owner: String, key: JitenKey, frequency: JitenFrequencyCache) =
        withWrite(owner) {
            frequenciesMap[key] = frequency
        }

    // ── Internals ──────────────────────────────────────────────────────
    private inline fun <T> withRead(owner: String, fallback: T, block: () -> T): T {
        beforeRead?.invoke()
        return synchronized(lock) {
            ensureLoadedLocked()
            if (owner.isEmpty() || boundOwner != owner) fallback else block()
        }
    }

    private fun withWrite(owner: String, block: () -> Unit) {
        synchronized(lock) {
            ensureLoadedLocked()
            if (owner.isEmpty() || boundOwner != owner) return
            block()
            persistLocked()
        }
    }

    private fun resetLocked() {
        boundOwner = null
        trackedSet = LinkedHashSet()
        resolvedMap = HashMap()
        statesMap = HashMap()
        frequenciesMap = HashMap()
        lastSyncAt = 0L
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        resetLocked()
        val dto = loadFileLocked() ?: return
        if (dto.version != 1) return
        boundOwner = dto.owner.takeIf { it.isNotEmpty() }
        trackedSet = LinkedHashSet(dto.tracked)
        resolvedMap = dto.resolved.toMutableMap()
        for ((token, values) in dto.states) {
            parseKey(token)?.let { statesMap[it] = values.toList() }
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

    private fun persistLocked() {
        try {
            val dto = JitenCacheFile(
                version = 1,
                owner = boundOwner.orEmpty(),
                tracked = trackedSet.toList(),
                resolved = resolvedMap.toMap(),
                states = statesMap.entries.associate { (key, values) -> keyToken(key) to values },
                frequencies = frequenciesMap.entries.associate { (key, value) -> keyToken(key) to value },
                lastSyncAt = lastSyncAt,
            )
            val text = json.encodeToString(JitenCacheFile.serializer(), dto)
            val target = file.absoluteFile
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent, "${target.name}.${System.nanoTime()}.tmp")
            try {
                tmp.writeText(text)
                // Rename is atomic on the same filesystem. If it fails, keep
                // the last good target untouched rather than clobbering it
                // with a non-atomic copy; the new state stays in memory.
                tmp.renameTo(target)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        } catch (_: Exception) {
            // Best-effort persistence: memory stays authoritative.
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
