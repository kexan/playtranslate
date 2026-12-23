package com.playtranslate.ui

import android.content.Context
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.playtranslate.OcrManager
import com.playtranslate.Prefs
import com.playtranslate.TestSecretCodec
import com.playtranslate.jiten.JitenCache
import com.playtranslate.jiten.JitenClient
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.RecordingTransport
import com.playtranslate.language.SourceLangId
import com.playtranslate.language.TokenSpan
import com.playtranslate.model.DictionaryEntry
import com.playtranslate.model.DictionaryResponse
import com.playtranslate.model.Headword
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/**
 * JitenReader's outline palette and the Definitions highlighter: local
 * dictionary identities resolved and read through one batch of Jiten calls,
 * mapped back to each token's box, with the JA/configured/toggle guards and
 * failure degradation.
 */
@RunWith(RobolectricTestRunner::class)
class JitenOverlayHighlighterTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dir: File
    private val transport = RecordingTransport()
    private lateinit var prefs: Prefs
    private lateinit var cache: JitenCache
    private lateinit var repo: JitenRepository

    private fun sp() = ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    @Before fun setUp() {
        sp().edit().clear().commit()
        dir = Files.createTempDirectory("jiten-overlay").toFile()
        prefs = Prefs(ctx, TestSecretCodec())
        prefs.jitenShowStatus = true
        cache = JitenCache(File(dir, "cache.json"))
        repo = JitenRepository(prefs, JitenClient(transport), cache)
    }

    @After fun tearDown() {
        sp().edit().clear().commit()
        dir.deleteRecursively()
    }

    private fun configureKey(key: String = "ak_A") {
        assertTrue(prefs.replaceJitenAccount(key, 9, "Mining"))
    }

    private fun entry(packId: Long, word: String, reading: String) = DictionaryEntry(
        slug = word,
        packId = packId,
        isCommon = false,
        tags = emptyList(),
        jlpt = emptyList(),
        headwords = listOf(Headword(word, reading)),
        senses = emptyList(),
    )

    private fun resolvedRow(
        wordId: Int,
        word: String,
        reading: String,
        readingIndex: Int?,
    ): String {
        val index = if (readingIndex == null) "" else ",\"readingIndex\":$readingIndex"
        return "{\"word\":\"$word\",\"reading\":\"$reading\",\"wordId\":$wordId$index}"
    }

    private fun resolvedBody(vararg rows: String): String =
        """{"resolved":[${rows.joinToString(",")}]}"""

    private fun lookupBatchBody(vararg rows: List<Int>): String =
        """{"result":[${rows.joinToString(",") { row -> "[${row.joinToString(",")}]" }}]}"""

    private fun line(): OcrManager.OcrLine =
        OcrManager.OcrLine(text = "x", bounds = Rect(0, 0, 10, 10))

    // ── palette ─────────────────────────────────────────────────────────

    @Test fun `palette maps JitenReader states and keeps other states on the default accent`() {
        assertEquals(JITEN_COLOR_NEW, jitenBoxHighlightColor(listOf(JitenStatusKind.NEW)))
        assertEquals(JITEN_COLOR_LEARNING, jitenBoxHighlightColor(listOf(JitenStatusKind.LEARNING)))
        assertEquals(JITEN_COLOR_DUE, jitenBoxHighlightColor(listOf(JitenStatusKind.DUE)))
        assertEquals(JITEN_COLOR_MUTED, jitenBoxHighlightColor(listOf(JitenStatusKind.BLACKLISTED)))
        assertEquals(JITEN_COLOR_MUTED, jitenBoxHighlightColor(listOf(JitenStatusKind.SUSPENDED)))
        for (kind in listOf(
            JitenStatusKind.MASTERED,
            JitenStatusKind.MATURE,
            JitenStatusKind.REDUNDANT,
            JitenStatusKind.TRACKED,
        )) {
            assertNull(kind.name, jitenBoxHighlightColor(listOf(kind)))
        }
        assertNull(jitenBoxHighlightColor(emptyList()))
    }

    @Test fun `combined states keep the palette priority`() {
        assertEquals(
            JITEN_COLOR_MUTED,
            jitenBoxHighlightColor(listOf(JitenStatusKind.DUE, JitenStatusKind.BLACKLISTED)),
        )
        assertEquals(
            JITEN_COLOR_MUTED,
            jitenBoxHighlightColor(listOf(JitenStatusKind.NEW, JitenStatusKind.SUSPENDED)),
        )
        assertEquals(
            JITEN_COLOR_DUE,
            jitenBoxHighlightColor(listOf(JitenStatusKind.LEARNING, JitenStatusKind.DUE)),
        )
        assertEquals(
            JITEN_COLOR_DUE,
            jitenBoxHighlightColor(listOf(JitenStatusKind.NEW, JitenStatusKind.DUE)),
        )
        assertEquals(
            JITEN_COLOR_NEW,
            jitenBoxHighlightColor(listOf(JitenStatusKind.LEARNING, JitenStatusKind.NEW)),
        )
        assertEquals(
            JITEN_COLOR_LEARNING,
            jitenBoxHighlightColor(listOf(JitenStatusKind.LEARNING, JitenStatusKind.MASTERED)),
        )
    }

    @Test fun `state code overload follows the same palette`() {
        assertEquals(JITEN_COLOR_NEW, jitenBoxHighlightColor(listOf(0), tracked = false))
        assertEquals(JITEN_COLOR_LEARNING, jitenBoxHighlightColor(listOf(1), tracked = false))
        assertEquals(JITEN_COLOR_DUE, jitenBoxHighlightColor(listOf(4), tracked = false))
        assertEquals(JITEN_COLOR_MUTED, jitenBoxHighlightColor(listOf(3), tracked = false))
        assertEquals(JITEN_COLOR_MUTED, jitenBoxHighlightColor(listOf(7), tracked = false))
        assertEquals(JITEN_COLOR_DUE, jitenBoxHighlightColor(listOf(1, 4), tracked = false))
        assertEquals(JITEN_COLOR_MUTED, jitenBoxHighlightColor(listOf(2, 7), tracked = false))
        assertNull(jitenBoxHighlightColor(listOf(5), tracked = false))
        assertNull(jitenBoxHighlightColor(listOf(2), tracked = false))
        assertNull(jitenBoxHighlightColor(listOf(6), tracked = false))
        assertNull(jitenBoxHighlightColor(null, tracked = true))
        assertNull(jitenBoxHighlightColor(null, tracked = false))
    }

    // ── highlighter ─────────────────────────────────────────────────────

    @Test fun `tokens batch resolve and read state colors by line and token index`() = runBlocking {
        configureKey()
        val entries = mapOf(
            "食べる" to entry(3, "食べる", "たべる"),
            "飲む" to entry(4, "飲む", "のむ"),
            "見る" to entry(5, "見る", "みる"),
            "消す" to entry(6, "消す", "けす"),
            "来る" to entry(7, "来る", "くる"),
        )
        val lookups = mutableListOf<Pair<String, String?>>()
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
            lookup = { word, reading ->
                lookups += word to reading
                entries[word]?.let { DictionaryResponse(listOf(it)) }
            },
        )
        val tokens = listOf(
            "食べる" to "たべる", "飲む" to "のむ",
            "見る" to "みる", "消す" to "けす", "来る" to "くる", "食べる" to "たべる",
        )
        val lineTokens = listOf(
            tokens.subList(0, 2).map { (w, r) -> TokenSpan(surface = w, lookupForm = w, reading = r) },
            tokens.subList(2, 6).map { (w, r) -> TokenSpan(surface = w, lookupForm = w, reading = r) },
        )
        val callsBefore = transport.calls.size
        transport.respond(
            200,
            resolvedBody(
                resolvedRow(3, "食べる", "たべる", 0),
                resolvedRow(4, "飲む", "のむ", 1),
                resolvedRow(5, "見る", "みる", 2),
                resolvedRow(6, "消す", "けす", 3),
                resolvedRow(7, "来る", "くる", 0),
            ),
        )
        transport.respond(
            200,
            lookupBatchBody(listOf(0), listOf(4), listOf(1), listOf(3), listOf(5)),
        )

        val colors = highlighter.highlights(
            SourceLangId.JA,
            listOf(line(), line()),
            lineTokens,
        )

        assertEquals(5, lookups.size)
        assertEquals("repeated token lookup is deduplicated", "食べる" to "たべる", lookups[0])
        assertEquals(callsBefore + 2, transport.calls.size)
        val resolveCall = transport.calls[callsBefore]
        assertTrue(resolveCall.url.endsWith("/user/vocabulary/resolve-words"))
        assertEquals(
            """{"pairs":[{"word":"食べる","reading":"たべる"},{"word":"飲む","reading":"のむ"},""" +
                """{"word":"見る","reading":"みる"},{"word":"消す","reading":"けす"},""" +
                """{"word":"来る","reading":"くる"}]}""",
            resolveCall.body,
        )
        val lookupCall = transport.calls[callsBefore + 1]
        assertTrue(lookupCall.url.endsWith("/reader/lookup-vocabulary"))
        assertEquals("""{"words":[[3,0],[4,1],[5,2],[6,3],[7,0]]}""", lookupCall.body)

        assertEquals(
            mapOf(
                (0 to 0) to JITEN_COLOR_NEW,
                (0 to 1) to JITEN_COLOR_DUE,
                (1 to 0) to JITEN_COLOR_LEARNING,
                (1 to 1) to JITEN_COLOR_MUTED,
                (1 to 3) to JITEN_COLOR_NEW,
            ),
            colors,
        )
        assertNull("mastered keeps the default accent", colors[1 to 2])
    }

    @Test fun `shared resolver pair surfaces reuse one echo and one state row`() = runBlocking {
        configureKey()
        val lookedUp = mutableListOf<Pair<String, String?>>()
        val eat = entry(123, "食べる", "たべる")
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
            lookup = { word, reading ->
                lookedUp += word to reading
                if (word == "食べる") DictionaryResponse(listOf(eat)) else null
            },
        )
        val tokens = listOf(
            TokenSpan(surface = "食べた", lookupForm = "食べる", reading = "たべた"),
            TokenSpan(surface = "食べる", lookupForm = "食べる", reading = "たべる"),
        )
        val callsBefore = transport.calls.size
        transport.respond(200, resolvedBody(resolvedRow(123, "食べる", "たべる", 1)))
        transport.respond(200, lookupBatchBody(listOf(4)))

        val colors = highlighter.highlights(
            SourceLangId.JA,
            listOf(line()),
            listOf(tokens),
        )

        assertEquals(2, lookedUp.size)
        assertEquals(callsBefore + 2, transport.calls.size)
        val resolveCall = transport.calls[callsBefore]
        assertEquals(
            """{"pairs":[{"word":"食べる","reading":"たべる"}]}""",
            resolveCall.body,
        )
        val lookupCall = transport.calls[callsBefore + 1]
        assertEquals("""{"words":[[123,1]]}""", lookupCall.body)
        assertEquals(
            mapOf((0 to 0) to JITEN_COLOR_DUE, (0 to 1) to JITEN_COLOR_DUE),
            colors,
        )
    }

    @Test fun `non JA, unconfigured, and status display off make no calls and no highlights`() = runBlocking {
        var lookups = 0
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
            lookup = { _, _ ->
                lookups++
                DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
            },
        )
        val tokens = listOf(listOf(TokenSpan("食べる", "食べる", "たべる")))

        configureKey()
        assertTrue(highlighter.highlights(SourceLangId.EN, listOf(line()), tokens).isEmpty())
        assertEquals("non-JA never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())

        prefs.jitenShowStatus = false
        assertTrue(highlighter.highlights(SourceLangId.JA, listOf(line()), tokens).isEmpty())
        assertEquals("status display off never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())

        prefs.jitenShowStatus = true
        sp().edit().remove("jiten_api_key").commit()
        assertTrue(highlighter.highlights(SourceLangId.JA, listOf(line()), tokens).isEmpty())
        assertEquals("no key never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun `no dictionary identity makes no network calls`() = runBlocking {
        configureKey()
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
            lookup = { word, _ ->
                when (word) {
                    "無し" -> null
                    else -> DictionaryResponse(listOf(entry(packId = -1L, word = "imported", reading = "いんぽーと")))
                }
            },
        )
        val colors = highlighter.highlights(
            SourceLangId.JA,
            listOf(line()),
            listOf(
                listOf(
                    TokenSpan("無し", "無し", "なし"),
                    TokenSpan("imported", "imported", "いんぽーと"),
                ),
            ),
        )

        assertTrue(colors.isEmpty())
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun `resolver or state failure degrades to no highlights`() = runBlocking {
        configureKey()
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
            lookup = { _, _ -> DictionaryResponse(listOf(entry(3, "食べる", "たべる"))) },
        )
        val tokens = listOf(listOf(TokenSpan("食べる", "食べる", "たべる")))

        transport.respond(500, """{"error":"down"}""")
        val callsBefore = transport.calls.size
        assertTrue(highlighter.highlights(SourceLangId.JA, listOf(line()), tokens).isEmpty())
        assertEquals(1, transport.calls.size - callsBefore)

        // Resolve succeeded, state read-back failed: no cached state to
        // highlight, so the boxes keep their default accent.
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respond(500, """{"error":"down"}""")
        assertTrue(highlighter.highlights(SourceLangId.JA, listOf(line()), tokens).isEmpty())
    }

    @Test fun `malformed preferences degrade to no highlights`() = runBlocking {
        val failingPrefs = Prefs(ctx, TestSecretCodec(encryptWorks = true, decryptWorks = false))
        // Seed a readable key under a working codec, then read it under a
        // codec that has lost the key: the guard read throws or yields no
        // key; either way highlights are empty, not a crash.
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining"))
        var lookups = 0
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = failingPrefs,
            repository = repo,
            lookup = { _, _ ->
                lookups++
                DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
            },
        )
        val colors = highlighter.highlights(
            SourceLangId.JA,
            listOf(line()),
            listOf(listOf(TokenSpan("食べる", "食べる", "たべる"))),
        )
        assertTrue(colors.isEmpty())
        assertEquals(0, lookups)
        assertTrue(transport.calls.isEmpty())
    }
}
