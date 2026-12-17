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
}
