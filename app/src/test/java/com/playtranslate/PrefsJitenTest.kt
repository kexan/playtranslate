package com.playtranslate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.playtranslate.jiten.rejectingSecretCodec
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PrefsJitenTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun sp() =
        ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    private fun assertPreserved(storedKey: String?) {
        assertEquals(storedKey, sp().getString("jiten_api_key", null))
        assertEquals(7, sp().getInt("jiten_deck_id", -1))
        assertEquals("Mining", sp().getString("jiten_deck_name", ""))
        assertTrue(sp().getBoolean("jiten_deck_active", false))
    }

    @Before fun clearPrefs() { sp().edit().clear().commit() }
    @After fun tearDown() { sp().edit().clear().commit() }

    @Test fun `jiten prefs defaults`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        assertEquals("", prefs.jitenApiKey)
        assertEquals(-1, prefs.jitenDeckId)
        assertEquals("", prefs.jitenDeckName)
        assertFalse(prefs.jitenDeckIsActive)
        assertTrue(prefs.jitenShowStatus)
        assertTrue(prefs.jitenShowFrequency)
        assertFalse(prefs.jitenUseTwoGrades)
    }

    @Test fun `saving jiten key returns it and stores no plaintext at rest`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        assertTrue(prefs.replaceJitenAccount("ak_secret", -1, ""))
        assertEquals("ak_secret", prefs.jitenApiKey)
        assertEquals(
            TestSecretCodec.enc("jiten_api_key", "ak_secret"),
            sp().getString("jiten_api_key", null),
        )
        assertTrue(sp().all.values.none { it.toString() == "ak_secret" })
    }

    @Test fun `clearing jiten key reads empty`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        assertTrue(prefs.replaceJitenAccount("ak_secret", -1, ""))
        assertTrue(prefs.replaceJitenAccount("", -1, ""))
        assertEquals("", prefs.jitenApiKey)
    }

    @Test fun `deck and display toggles round-trip`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        prefs.jitenDeckId = 42
        prefs.jitenDeckName = "Core 2k"
        prefs.jitenDeckIsActive = true
        prefs.jitenShowStatus = false
        prefs.jitenShowFrequency = false
        prefs.jitenUseTwoGrades = true
        val again = Prefs(ctx, TestSecretCodec())
        assertEquals(42, again.jitenDeckId)
        assertEquals("Core 2k", again.jitenDeckName)
        assertTrue(again.jitenDeckIsActive)
        assertFalse(again.jitenShowStatus)
        assertFalse(again.jitenShowFrequency)
        assertTrue(again.jitenUseTwoGrades)
    }

    @Test fun `jiten account transaction commits key and deck together and preserves previous on failure`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        assertTrue(prefs.replaceJitenAccount("ak_old", 7, "Mining", true))
        val oldStored = sp().getString("jiten_api_key", null)

        // Encryption failure leaves key and both deck fields untouched.
        assertFalse(Prefs(ctx, TestSecretCodec(encryptWorks = false)).replaceJitenAccount("ak_new", -1, ""))
        assertPreserved(oldStored)

        // Verification failure also leaves everything untouched.
        assertFalse(
            Prefs(ctx, rejectingSecretCodec("ak_bad")).replaceJitenAccount("ak_bad", -1, ""),
        )
        assertPreserved(oldStored)

        // Commit failure restores all fields to the previous account.
        prefs.jitenCommitForTest = { false }
        assertFalse(prefs.replaceJitenAccount("ak_new", 9, "New", true))
        prefs.jitenCommitForTest = null
        assertPreserved(oldStored)
        assertEquals("ak_old", Prefs(ctx, TestSecretCodec()).jitenApiKey)

        // Success publishes key + cleared deck atomically; clearing works too.
        assertTrue(prefs.replaceJitenAccount("ak_new", -1, ""))
        assertEquals("ak_new", Prefs(ctx, TestSecretCodec()).jitenApiKey)
        assertEquals(-1, sp().getInt("jiten_deck_id", 7))
        assertEquals("", sp().getString("jiten_deck_name", "x"))
        assertFalse(sp().getBoolean("jiten_deck_active", true))
        assertTrue(prefs.replaceJitenAccount("", -1, ""))
        assertEquals("", Prefs(ctx, TestSecretCodec()).jitenApiKey)
    }

    @Test fun `failed commit after editor changes memory still restores previous account and deck`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        assertTrue(prefs.replaceJitenAccount("ak_old", 7, "Mining", true))
        val oldStored = sp().getString("jiten_api_key", null)
        var mutated = false
        prefs.jitenCommitForTest = { editor ->
            // Apply the staged candidate values to memory first, so the
            // rollback path is exercised against actually-changed values.
            editor.apply()
            mutated = sp().getString("jiten_api_key", null) != oldStored
            false
        }
        try {
            assertFalse(prefs.replaceJitenAccount("ak_new", 9, "New", true))
        } finally {
            prefs.jitenCommitForTest = null
        }

        assertTrue("test seam must have applied the candidate values", mutated)
        assertEquals(oldStored, sp().getString("jiten_api_key", null))
        assertEquals(7, sp().getInt("jiten_deck_id", -1))
        assertEquals("Mining", sp().getString("jiten_deck_name", ""))
        assertEquals("ak_old", prefs.jitenApiKey)
        assertEquals(7, prefs.jitenDeckId)
        assertEquals("Mining", prefs.jitenDeckName)
        assertTrue(prefs.jitenDeckIsActive)
        val reopened = Prefs(ctx, TestSecretCodec())
        assertEquals("ak_old", reopened.jitenApiKey)
        assertEquals(7, reopened.jitenDeckId)
        assertEquals("Mining", reopened.jitenDeckName)
        assertTrue(reopened.jitenDeckIsActive)
    }
}
