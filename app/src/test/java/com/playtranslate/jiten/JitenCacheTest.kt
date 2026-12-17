package com.playtranslate.jiten

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class JitenCacheTest {
    private val dir = Files.createTempDirectory("jiten-cache").toFile()
    private val file = File(dir, "cache.json")

    private val owner = "ownerA"

    @Test fun `tracked keys persist across instances and reflect sync state`() {
        val cache = JitenCache(file)
        cache.bindOwner(owner)
        assertFalse(cache.hasSynced(owner))
        assertEquals(0, cache.trackedCount(owner))
        assertFalse(cache.isTracked(owner, JitenKey(1, 0)))
        cache.replaceTracked(owner, listOf(JitenKey(1, 0), JitenKey(2, 1)), nowMs = 100)
        val again = JitenCache(file)
        assertTrue(again.hasSynced(owner))
        assertEquals(100L, again.lastSyncAt(owner))
        assertEquals(2, again.trackedCount(owner))
        assertTrue(again.isTracked(owner, JitenKey(1, 0)))
        assertFalse(again.isTracked(owner, JitenKey(3, 0)))
    }

    @Test fun `malformed and older-schema cache reads as empty`() {
        file.writeText("{not json")
        assertFalse(JitenCache(file).hasSynced(owner))
        file.writeText("""{"version":0,"owner":"ownerA","tracked":[{"wordId":1,"readingIndex":0}],"lastSyncAt":5}""")
        val old = JitenCache(file)
        assertFalse(old.hasSynced(owner))
        assertFalse(old.isTracked(owner, JitenKey(1, 0)))
        old.bindOwner(owner)
        old.replaceTracked(owner, listOf(JitenKey(9, 0)), 5)
        assertTrue(JitenCache(file).isTracked(owner, JitenKey(9, 0)))
    }

    @Test fun `wrong owner reads are non-destructive and other account data survives`() {
        val cache = JitenCache(file)
        cache.bindOwner(owner)
        cache.replaceTracked(owner, listOf(JitenKey(9, 0)), 5)
        cache.putStates(owner, JitenKey(9, 0), listOf(5))
        cache.putFrequency(owner, JitenKey(9, 0), JitenFrequencyCache(12, 0.5, fetchedAtMs = 1000))
        assertFalse(cache.hasSynced("ownerB"))
        assertFalse(cache.isTracked("ownerB", JitenKey(9, 0)))
        assertNull(cache.states("ownerB", JitenKey(9, 0)))
        assertNull(cache.frequency("ownerB", JitenKey(9, 0), nowMs = 1100, ttlMs = 500))
        assertNull(cache.storedFrequency("ownerB", JitenKey(9, 0)))
        // The wrong-owner read did not delete or mutate ownerA's data.
        assertTrue(cache.hasSynced(owner))
        assertTrue(cache.isTracked(owner, JitenKey(9, 0)))
        assertEquals(listOf(5), cache.states(owner, JitenKey(9, 0)))
        val reloaded = JitenCache(file)
        assertTrue(reloaded.isTracked(owner, JitenKey(9, 0)))
        assertEquals(listOf(5), reloaded.states(owner, JitenKey(9, 0)))
        // Only an explicit bind (under the repository lock) may change ownership.
        reloaded.bindOwner("ownerB")
        assertFalse(reloaded.hasSynced(owner))
        assertFalse(reloaded.hasSynced("ownerB"))
    }

    @Test fun `frequency honors ttl and keeps stale entry readable`() {
        val cache = JitenCache(file)
        cache.bindOwner(owner)
        cache.putFrequency(owner, JitenKey(3, 1), JitenFrequencyCache(12, 0.5, fetchedAtMs = 1000))
        assertEquals(12, cache.frequency(owner, JitenKey(3, 1), nowMs = 1100, ttlMs = 500)?.rank)
        assertNull(cache.frequency(owner, JitenKey(3, 1), nowMs = 1600, ttlMs = 500))
        assertEquals(12, cache.storedFrequency(owner, JitenKey(3, 1))?.rank)
    }

    @Test fun `states and resolved entries persist and clear`() {
        val cache = JitenCache(file)
        cache.bindOwner(owner)
        cache.putStates(owner, JitenKey(1, 0), listOf(1, 5))
        val key = JitenCache.resolveKey(JitenWordIdentity(1, "食べる", "たべる", "食べる"))
        cache.putResolved(owner, key, JitenKey(1, 0))
        val again = JitenCache(file)
        assertEquals(listOf(1, 5), again.states(owner, JitenKey(1, 0)))
        assertEquals(JitenKey(1, 0), again.resolved(owner, key))
        again.removeStates(owner, JitenKey(1, 0))
        assertNull(again.states(owner, JitenKey(1, 0)))
        again.clear()
        assertFalse(again.hasSynced(owner))
        assertFalse(JitenCache(file).hasSynced(owner))
    }
}
