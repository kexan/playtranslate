package com.playtranslate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.playtranslate.security.SecretCodec
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class PrefsJitenTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun sp() =
        ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    @Before fun clearPrefs() { sp().edit().clear().commit() }
    @After fun tearDown() { sp().edit().clear().commit() }

    @Test fun `jiten prefs defaults`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        assertEquals("", prefs.jitenApiKey)
        assertEquals(-1, prefs.jitenDeckId)
        assertEquals("", prefs.jitenDeckName)
        assertTrue(prefs.jitenShowStatus)
        assertTrue(prefs.jitenShowFrequency)
    }

    @Test fun `saving jiten key returns it and stores no plaintext at rest`() {
        val prefs = Prefs(ctx, TestSecretCodec())

        prefs.jitenApiKey = "ak_secret"

        assertEquals("ak_secret", prefs.jitenApiKey)
        assertEquals(
            TestSecretCodec.enc("jiten_api_key", "ak_secret"),
            sp().getString("jiten_api_key", null),
        )
        assertTrue(sp().all.values.none { it.toString() == "ak_secret" })
        val prefsFile = File(ctx.applicationInfo.dataDir, "shared_prefs/playtranslate_prefs.xml")
        if (prefsFile.exists()) {
            // The reversible test codec embeds the plaintext after its slot
            // prefix; what matters is that no stored value equals the key.
            assertFalse(prefsFile.readText().contains(">ak_secret<"))
        }
    }

    @Test fun `clearing jiten key reads empty`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        prefs.jitenApiKey = "ak_secret"

        prefs.jitenApiKey = ""

        assertEquals("", prefs.jitenApiKey)
    }

    @Test fun `deck and display toggles round-trip`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        prefs.jitenDeckId = 42
        prefs.jitenDeckName = "Core 2k"
        prefs.jitenShowStatus = false
        prefs.jitenShowFrequency = false

        val again = Prefs(ctx, TestSecretCodec())
        assertEquals(42, again.jitenDeckId)
        assertEquals("Core 2k", again.jitenDeckName)
        assertFalse(again.jitenShowStatus)
        assertFalse(again.jitenShowFrequency)
    }

    @Test fun `a key write whose encryption fails leaves the saved value intact`() {
        Prefs(ctx, TestSecretCodec()).jitenApiKey = "ak_secret"

        val broken = Prefs(ctx, TestSecretCodec(encryptWorks = false))
        broken.jitenApiKey = "ak_new"

        assertEquals("ak_secret", broken.jitenApiKey)
        assertEquals("ak_secret", Prefs(ctx, TestSecretCodec()).jitenApiKey)
    }

    @Test fun `jiten key replacement verifies before publishing and preserves the previous secret on failure`() {
        val good = Prefs(ctx, TestSecretCodec())
        good.jitenApiKey = "ak_old"
        val oldStored = sp().getString("jiten_api_key", null)
        assertEquals(TestSecretCodec.enc("jiten_api_key", "ak_old"), oldStored)

        // Encryption unavailable: nothing is written.
        assertFalse(Prefs(ctx, TestSecretCodec(encryptWorks = false)).replaceJitenApiKey("ak_new"))
        assertEquals(oldStored, sp().getString("jiten_api_key", null))
        assertEquals("ak_old", Prefs(ctx, TestSecretCodec()).jitenApiKey)

        // Encryption works but verification cannot decrypt the new blob.
        assertFalse(Prefs(ctx, TestSecretCodec(decryptWorks = false)).replaceJitenApiKey("ak_new"))
        assertEquals(oldStored, sp().getString("jiten_api_key", null))
        assertEquals("ak_old", Prefs(ctx, TestSecretCodec()).jitenApiKey)

        // Old ciphertext still decrypts, but a specific candidate does not.
        val rejectCandidate = object : SecretCodec {
            private val delegate = TestSecretCodec()
            override fun encrypt(context: String, plaintext: String): String? =
                delegate.encrypt(context, plaintext)
            override fun decrypt(context: String, stored: String): String? =
                if (stored == TestSecretCodec.enc(context, "ak_bad")) null
                else delegate.decrypt(context, stored)
        }
        val rejecting = Prefs(ctx, rejectCandidate)
        assertEquals("ak_old", rejecting.jitenApiKey)
        assertFalse(rejecting.replaceJitenApiKey("ak_bad"))
        assertEquals(oldStored, sp().getString("jiten_api_key", null))
        assertEquals("ak_old", Prefs(ctx, TestSecretCodec()).jitenApiKey)

        // A verified candidate publishes and round-trips.
        assertTrue(rejecting.replaceJitenApiKey("ak_good"))
        assertEquals(
            TestSecretCodec.enc("jiten_api_key", "ak_good"),
            sp().getString("jiten_api_key", null),
        )
        assertEquals("ak_good", rejecting.jitenApiKey)
        assertEquals("ak_good", Prefs(ctx, TestSecretCodec()).jitenApiKey)

        // Clearing through the replacement path also publishes synchronously.
        assertTrue(rejecting.replaceJitenApiKey(""))
        assertEquals("", rejecting.jitenApiKey)
    }

    @Test fun `jiten account transaction commits key and deck together and preserves previous on failure`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        prefs.jitenApiKey = "ak_old"
        prefs.jitenDeckId = 7
        prefs.jitenDeckName = "Mining"
        val oldStored = sp().getString("jiten_api_key", null)

        // Encryption failure leaves key and both deck fields untouched.
        assertFalse(Prefs(ctx, TestSecretCodec(encryptWorks = false)).replaceJitenAccount("ak_new", -1, ""))
        assertEquals(oldStored, sp().getString("jiten_api_key", null))
        assertEquals(7, sp().getInt("jiten_deck_id", -1))
        assertEquals("Mining", sp().getString("jiten_deck_name", ""))

        // Verification failure also leaves everything untouched.
        val rejectCandidate = object : SecretCodec {
            private val delegate = TestSecretCodec()
            override fun encrypt(context: String, plaintext: String): String? =
                delegate.encrypt(context, plaintext)
            override fun decrypt(context: String, stored: String): String? =
                if (stored == TestSecretCodec.enc(context, "ak_bad")) null
                else delegate.decrypt(context, stored)
        }
        assertFalse(Prefs(ctx, rejectCandidate).replaceJitenAccount("ak_bad", -1, ""))
        assertEquals(oldStored, sp().getString("jiten_api_key", null))
        assertEquals(7, sp().getInt("jiten_deck_id", -1))
        assertEquals("Mining", sp().getString("jiten_deck_name", ""))

        // Commit failure restores all three fields to the previous account.
        prefs.jitenCommitForTest = { false }
        assertFalse(prefs.replaceJitenAccount("ak_new", 9, "New"))
        prefs.jitenCommitForTest = null
        assertEquals(oldStored, sp().getString("jiten_api_key", null))
        assertEquals(7, sp().getInt("jiten_deck_id", -1))
        assertEquals("Mining", sp().getString("jiten_deck_name", ""))
        assertEquals("ak_old", Prefs(ctx, TestSecretCodec()).jitenApiKey)

        // Success publishes key + cleared deck atomically; clearing works too.
        assertTrue(prefs.replaceJitenAccount("ak_new", -1, ""))
        assertEquals("ak_new", Prefs(ctx, TestSecretCodec()).jitenApiKey)
        assertEquals(-1, sp().getInt("jiten_deck_id", 7))
        assertEquals("", sp().getString("jiten_deck_name", "x"))
        assertTrue(prefs.replaceJitenAccount("", -1, ""))
        assertEquals("", Prefs(ctx, TestSecretCodec()).jitenApiKey)
    }

    @Test fun `failed commit after editor changes memory still restores previous account and deck`() {
        val prefs = Prefs(ctx, TestSecretCodec())
        prefs.jitenApiKey = "ak_old"
        prefs.jitenDeckId = 7
        prefs.jitenDeckName = "Mining"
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
            assertFalse(prefs.replaceJitenAccount("ak_new", 9, "New"))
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
        val reopened = Prefs(ctx, TestSecretCodec())
        assertEquals("ak_old", reopened.jitenApiKey)
        assertEquals(7, reopened.jitenDeckId)
        assertEquals("Mining", reopened.jitenDeckName)
    }
}
