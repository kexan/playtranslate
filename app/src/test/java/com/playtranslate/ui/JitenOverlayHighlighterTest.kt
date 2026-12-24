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
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.RecordingTransport
import com.playtranslate.jiten.jitenDisplayedWordIdentity
import com.playtranslate.language.PreloadResult
import com.playtranslate.language.SourceLangId
import com.playtranslate.language.SourceLanguageEngine
import com.playtranslate.language.SourceLanguageEngines
import com.playtranslate.language.SourceLanguageProfiles
import com.playtranslate.language.TokenSpan
import com.playtranslate.model.DictionaryEntry
import com.playtranslate.model.DictionaryResponse
import com.playtranslate.model.Headword
import com.playtranslate.model.headwordDisplay
import com.playtranslate.model.selectHeadword
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * JitenReader's outline palette and the Definitions highlighter: local
 * dictionary identities resolved and read through one batch of Jiten calls,
 * mapped back to each token's box, with the JA/configured/toggle guards,
 * authoritative-state requirement, publication/account checks and failure
 * degradation.
 */
@RunWith(RobolectricTestRunner::class)
class JitenOverlayHighlighterTest {

    private class FakeEngine(
        private val lookupWord: suspend (String, String?) -> DictionaryResponse?,
    ) : SourceLanguageEngine {
        override val profile = SourceLanguageProfiles[SourceLangId.JA]
        override suspend fun preload(): PreloadResult = PreloadResult.Success
        override suspend fun tokenize(text: String): List<TokenSpan> = emptyList()
        override suspend fun lookup(word: String, reading: String?): DictionaryResponse? =
            lookupWord(word, reading)
        override fun close() {}
    }

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dir: File
    private val transport = RecordingTransport()
    private lateinit var prefs: Prefs
    private lateinit var cache: JitenCache
    private lateinit var repo: JitenRepository

    @Suppress("UNCHECKED_CAST")
    private val engines: ConcurrentHashMap<SourceLangId, SourceLanguageEngine>
        get() = ReflectionHelpers.getStaticField(SourceLanguageEngines::class.java, "cache")

    private fun sp() = ctx.getSharedPreferences("playtranslate_prefs", Context.MODE_PRIVATE)

    @Before fun setUp() {
        sp().edit().clear().commit()
        SourceLanguageEngines.release(SourceLangId.JA)
        SourceLanguageEngines.release(SourceLangId.EN)
        dir = Files.createTempDirectory("jiten-overlay").toFile()
        prefs = Prefs(ctx, TestSecretCodec())
        prefs.jitenHighlightOverlay = true
        prefs.jitenHighlightSource = true
        cache = JitenCache(File(dir, "cache.json"))
        repo = JitenRepository(prefs, JitenClient(transport), cache)
    }

    @After fun tearDown() {
        SourceLanguageEngines.release(SourceLangId.JA)
        SourceLanguageEngines.release(SourceLangId.EN)
        sp().edit().clear().commit()
        dir.deleteRecursively()
    }

    private fun configureKey(key: String = "ak_A") {
        assertTrue(prefs.replaceJitenAccount(key, 9, "Mining", true))
    }

    private fun installEngine(
        id: SourceLangId,
        lookup: suspend (String, String?) -> DictionaryResponse?,
    ) {
        engines[id] = FakeEngine(lookup)
    }

    private fun highlighter(
        lookup: suspend (String, String?) -> DictionaryResponse?,
    ): JitenOverlayHighlighter {
        installEngine(SourceLangId.JA, lookup)
        return JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
        )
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
        com.playtranslate.jiten.jitenLookupBatchBody(rows.toList())

    private fun line(): OcrManager.OcrLine =
        OcrManager.OcrLine(text = "x", bounds = Rect(0, 0, 10, 10))

    private fun tapSpan(
        range: IntRange,
        lookupForm: String,
        reading: String,
        surface: String = lookupForm,
    ) = SourceWordLookup.TapSpan(
        range, lookupForm, reading, TokenSpan(surface, lookupForm, reading),
    )

    // ── palette ─────────────────────────────────────────────────────────

    @Test fun `palette maps JitenReader states and leaves other states unstyled`() {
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
        assertTrue("precondition: key configured", prefs.jitenApiKey.isNotBlank())
        assertTrue("precondition: overlay highlights on", prefs.jitenHighlightOverlay)
        val entries = mapOf(
            "食べる" to entry(3, "食べる", "たべる"),
            "飲む" to entry(4, "飲む", "のむ"),
            "見る" to entry(5, "見る", "みる"),
            "消す" to entry(6, "消す", "けす"),
            "来る" to entry(7, "来る", "くる"),
        )
        val lookups = mutableListOf<Pair<String, String?>>()
        val highlighter = highlighter { word, reading ->
            lookups += word to reading
            entries[word]?.let { DictionaryResponse(listOf(it)) }
        }
        assertTrue("precondition: eligibility", highlighter.isEligible(SourceLangId.JA))
        assertTrue("precondition: fake engine cached", SourceLanguageEngines.get(ctx, SourceLangId.JA) === engines[SourceLangId.JA])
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

        val result = highlighter.highlights(
            SourceLangId.JA,
            listOf(line(), line()),
            lineTokens,
        )
        val colors = result.colors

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
        assertTrue(result.isCurrent())
        assertTrue("an eligible, current classification activates the palette", result.paletteActive)
        assertEquals(
            JitenWordIdentity(3, "食べる", "たべる", "食べる"),
            result.identitiesBySlot[0 to 0],
        )
        assertEquals(
            JitenWordIdentity(5, "見る", "みる", "見る"),
            result.identitiesBySlot[1 to 0],
        )
        assertEquals("every classified slot carries its identity", 6, result.identitiesBySlot.size)
    }

    @Test fun `authoritative neutral states activate the palette with no colors`() = runBlocking {
        configureKey()
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val tokens = listOf(listOf(TokenSpan("食べる", "食べる", "たべる")))
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respond(200, lookupBatchBody(listOf(5)))

        val result = highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)

        assertTrue("mastered has no palette color", result.colors.isEmpty())
        assertTrue("but Jiten styling is active and current", result.paletteActive)
        assertTrue(result.isCurrent())
        assertEquals(
            mapOf((0 to 0) to JitenWordIdentity(3, "食べる", "たべる", "食べる")),
            result.identitiesBySlot,
        )
    }

    @Test fun `multi-reading box slot identity matches the visible lens row`() = runBlocking {
        configureKey()
        val multi = DictionaryEntry(
            slug = "明日",
            packId = 3,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(
                Headword("明日", "あした"),
                Headword("明日", "あす"),
            ),
            senses = emptyList(),
        )
        val highlighter = highlighter { word, _ ->
            if (word == "明日") DictionaryResponse(listOf(multi)) else null
        }
        // The tokenizer gave no reading hint for the kana surface: the box
        // must still select the reading the lens row displays (あす), not
        // the entry's first reading.
        val token = TokenSpan(surface = "あす", lookupForm = "明日", reading = null)
        transport.respond(200, resolvedBody(resolvedRow(3, "明日", "あす", 1)))
        transport.respond(200, lookupBatchBody(listOf(0)))

        val result = highlighter.highlights(
            SourceLangId.JA,
            listOf(line()),
            listOf(listOf(token)),
        )

        val boxIdentity = result.identitiesBySlot[0 to 0]
        val readingHint = token.reading?.ifBlank { null }
        val display = multi.headwordDisplay(
            multi.selectHeadword(token.surface, token.lookupForm, readingHint),
            token.surface,
        )
        val lensRowIdentity = jitenDisplayedWordIdentity(
            multi, display, token.lookupForm, display.reading, token.surface,
        )
        assertEquals("box identity equals the visible lens row's identity", lensRowIdentity, boxIdentity)
        assertEquals(JitenWordIdentity(3, "明日", "あす", "あす"), boxIdentity)
        assertEquals(mapOf((0 to 0) to JITEN_COLOR_NEW), result.colors)
    }

    @Test fun `shared resolver pair surfaces reuse one echo and one state row`() = runBlocking {
        configureKey()
        val lookedUp = mutableListOf<Pair<String, String?>>()
        val eat = entry(123, "食べる", "たべる")
        val highlighter = highlighter { word, reading ->
            lookedUp += word to reading
            if (word == "食べる") DictionaryResponse(listOf(eat)) else null
        }
        val tokens = listOf(
            TokenSpan(surface = "食べた", lookupForm = "食べる", reading = "たべた"),
            TokenSpan(surface = "食べる", lookupForm = "食べる", reading = "たべる"),
        )
        val callsBefore = transport.calls.size
        transport.respond(200, resolvedBody(resolvedRow(123, "食べる", "たべる", 1)))
        transport.respond(200, lookupBatchBody(listOf(4)))

        val result = highlighter.highlights(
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
            result.colors,
        )
    }

    @Test fun `non JA, unconfigured, and overlay toggle off make no calls and no highlights`() = runBlocking {
        var lookups = 0
        installEngine(SourceLangId.JA) { _, _ ->
            lookups++
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        installEngine(SourceLangId.EN) { _, _ ->
            lookups++
            DictionaryResponse(listOf(entry(4, "eat", "eat")))
        }
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
        )
        val tokens = listOf(listOf(TokenSpan("食べる", "食べる", "たべる")))

        configureKey()
        val nonJa = highlighter.highlights(SourceLangId.EN, listOf(line()), tokens)
        assertTrue(nonJa.colors.isEmpty())
        assertFalse("non-JA falls back to accent markers", nonJa.paletteActive)
        assertEquals("non-JA never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())

        prefs.jitenHighlightOverlay = false
        val toggleOff = highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)
        assertTrue(toggleOff.colors.isEmpty())
        assertFalse("overlay toggle off falls back to accent markers", toggleOff.paletteActive)
        assertEquals("overlay toggle off never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())

        prefs.jitenHighlightOverlay = true
        prefs.jitenShowStatus = false
        assertTrue(
            "status display flag does not gate highlights",
            highlighter.isEligible(SourceLangId.JA),
        )
        prefs.jitenShowStatus = true
        sp().edit().remove("jiten_api_key").commit()
        val noKey = highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)
        assertTrue(noKey.colors.isEmpty())
        assertFalse("no key falls back to accent markers", noKey.paletteActive)
        assertEquals("no key never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun `no dictionary identity makes no network calls`() = runBlocking {
        configureKey()
        val highlighter = highlighter { word, _ ->
            when (word) {
                "無し" -> null
                else -> DictionaryResponse(
                    listOf(entry(packId = -1L, word = "imported", reading = "いんぽーと")),
                )
            }
        }
        val result = highlighter.highlights(
            SourceLangId.JA,
            listOf(line()),
            listOf(
                listOf(
                    TokenSpan("無し", "無し", "なし"),
                    TokenSpan("imported", "imported", "いんぽーと"),
                ),
            ),
        )

        assertTrue(result.colors.isEmpty())
        assertFalse("no classified identity falls back to accent markers", result.paletteActive)
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun `resolver or state failure degrades to no highlights`() = runBlocking {
        configureKey()
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val tokens = listOf(listOf(TokenSpan("食べる", "食べる", "たべる")))

        transport.respond(500, """{"error":"down"}""")
        val callsBefore = transport.calls.size
        val failedResolve = highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)
        assertTrue(failedResolve.colors.isEmpty())
        assertFalse("a failed resolve falls back to accent markers", failedResolve.paletteActive)
        assertEquals(1, transport.calls.size - callsBefore)

        // Resolve succeeded, state read-back failed: no cached state to
        // highlight, so the boxes keep their default accent.
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respond(500, """{"error":"down"}""")
        val failedStates = highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)
        assertTrue(failedStates.colors.isEmpty())
        assertFalse("a failed state read falls back to accent markers", failedStates.paletteActive)
    }

    @Test fun `a failed state refresh does not paint warm cached colors`() = runBlocking {
        configureKey()
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val tokens = listOf(listOf(TokenSpan("食べる", "食べる", "たべる")))

        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respond(200, lookupBatchBody(listOf(0)))
        val warm = highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)
        assertEquals(mapOf((0 to 0) to JITEN_COLOR_NEW), warm.colors)
        assertTrue(warm.isCurrent())

        // Resolution is cached; only the state lookup runs and it fails.
        // resolveStatuses answers with the warm cache non-authoritatively,
        // which must not be painted as a fresh highlight.
        val callsBefore = transport.calls.size
        transport.respond(500, """{"error":"down"}""")
        val failed = highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)
        assertTrue("non-authoritative cached colors are not painted", failed.colors.isEmpty())
        assertFalse("a failed state refresh falls back to accent markers", failed.paletteActive)
        assertEquals(1, transport.calls.size - callsBefore)
        assertTrue(transport.last.url.endsWith("/reader/lookup-vocabulary"))
        assertFalse(failed.isCurrent())
    }

    @Test fun `highlight result stops being current on toggle off or account rotation`() = runBlocking {
        configureKey("ak_A")
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val sessionA = repo.session()!!
        val tokens = listOf(listOf(TokenSpan("食べる", "食べる", "たべる")))
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respond(200, lookupBatchBody(listOf(0)))
        val result = highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)
        assertEquals(mapOf((0 to 0) to JITEN_COLOR_NEW), result.colors)
        assertTrue(result.isCurrent())
        assertTrue("update eligibility is current", highlighter.isCurrent(SourceLangId.JA, sessionA))

        prefs.jitenHighlightOverlay = false
        assertFalse("toggle off invalidates publication", result.isCurrent())
        assertFalse("toggle off rejects updates", highlighter.isCurrent(SourceLangId.JA, sessionA))
        assertEquals(
            "toggle off is an eligibility rejection",
            JitenUpdateCheck.INELIGIBLE,
            highlighter.updateCheck(SourceLangId.JA, sessionA),
        )
        prefs.jitenHighlightOverlay = true
        assertTrue(result.isCurrent())
        assertTrue(highlighter.isCurrent(SourceLangId.JA, sessionA))
        assertEquals(JitenUpdateCheck.ALLOWED, highlighter.updateCheck(SourceLangId.JA, sessionA))
        prefs.jitenShowStatus = false
        assertTrue("status display flag does not invalidate highlights", result.isCurrent())
        prefs.jitenShowStatus = true

        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_B").getOrThrow()
        val sessionB = repo.session()!!
        assertFalse("account rotation invalidates publication", result.isCurrent())
        assertFalse("account rotation rejects A's updates", highlighter.isCurrent(SourceLangId.JA, sessionA))
        assertEquals(
            "A's update is stale, not an eligibility failure",
            JitenUpdateCheck.STALE_SESSION,
            highlighter.updateCheck(SourceLangId.JA, sessionA),
        )
        assertTrue("B's updates are accepted without a reload", highlighter.isCurrent(SourceLangId.JA, sessionB))
        assertEquals(JitenUpdateCheck.ALLOWED, highlighter.updateCheck(SourceLangId.JA, sessionB))
    }

    @Test fun `a producing session A update is rejected after rotation before any batch`() = runBlocking {
        configureKey("ak_A")
        val sessionA = repo.session()!!
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
        )
        // No highlights() call: never bind a session from a batch.
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_B").getOrThrow()
        val sessionB = repo.session()!!

        assertFalse("A's update is not validated against current B", highlighter.isCurrent(SourceLangId.JA, sessionA))
        assertEquals(
            JitenUpdateCheck.STALE_SESSION,
            highlighter.updateCheck(SourceLangId.JA, sessionA),
        )
        assertTrue("B's update is current without a batch", highlighter.isCurrent(SourceLangId.JA, sessionB))
        assertEquals(JitenUpdateCheck.ALLOWED, highlighter.updateCheck(SourceLangId.JA, sessionB))
    }

    @Test fun `account rotation while the status lookup is in flight returns no colors`() = runBlocking {
        configureKey("ak_A")
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val tokens = listOf(listOf(TokenSpan("食べる", "食べる", "たべる")))
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respondDelayed(200, lookupBatchBody(listOf(0)), gate) { entered.complete(Unit) }

        val pending = async(Dispatchers.Default) {
            highlighter.highlights(SourceLangId.JA, listOf(line()), tokens)
        }
        withTimeout(3000) { entered.await() }
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_B").getOrThrow()
        gate.complete(Unit)

        val result = withTimeout(3000) { pending.await() }
        assertTrue("the old account's colors are not returned", result.colors.isEmpty())
        assertFalse("an account-rotated batch falls back to accent markers", result.paletteActive)
    }

    @Test fun `eligibility changes emit on highlight toggle and account changes`() = runBlocking {
        configureKey("ak_A")
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
        )
        val events = Channel<Unit>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) {
            highlighter.changes(SourceLangId.JA).collect { events.send(Unit) }
        }
        try {
            delay(100)
            prefs.jitenHighlightOverlay = false
            withTimeout(3000) { events.receive() }
            prefs.jitenHighlightOverlay = true
            withTimeout(3000) { events.receive() }

            transport.respond(200, """{"mastered":0}""")
            repo.connect("ak_B").getOrThrow()
            withTimeout(3000) { events.receive() }
        } finally {
            collector.cancel()
        }
    }

    @Test fun `source surface observes its own toggle and eligibility is independent`() = runBlocking {
        configureKey("ak_A")
        val overlay = JitenOverlayHighlighter(
            context = ctx, prefs = prefs, repository = repo,
        )
        val source = JitenOverlayHighlighter(
            context = ctx, prefs = prefs, repository = repo,
            surface = JitenHighlightSurface.SOURCE,
        )
        prefs.jitenShowStatus = false
        assertTrue("overlay is eligible even with chips off", overlay.isEligible(SourceLangId.JA))
        assertTrue("source is eligible even with chips off", source.isEligible(SourceLangId.JA))

        prefs.jitenHighlightOverlay = false
        assertFalse("overlay toggle off disables overlay", overlay.isEligible(SourceLangId.JA))
        assertTrue("overlay toggle off leaves source alone", source.isEligible(SourceLangId.JA))
        prefs.jitenHighlightOverlay = true
        prefs.jitenHighlightSource = false
        assertTrue("source toggle off leaves overlay alone", overlay.isEligible(SourceLangId.JA))
        assertFalse("source toggle off disables source", source.isEligible(SourceLangId.JA))
        assertEquals(
            JitenUpdateCheck.INELIGIBLE,
            source.updateCheck(SourceLangId.JA, repo.session()!!),
        )
        prefs.jitenHighlightSource = true
        prefs.jitenShowStatus = true

        val events = Channel<Unit>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) {
            source.changes(SourceLangId.JA).collect { events.send(Unit) }
        }
        try {
            delay(100)
            prefs.jitenHighlightSource = false
            withTimeout(3000) { events.receive() }
            prefs.jitenHighlightSource = true
            withTimeout(3000) { events.receive() }
        } finally {
            collector.cancel()
        }
    }

    @Test fun `an unreadable eligibility preference is unknown and does not clear`() = runBlocking {
        configureKey("ak_A")
        val session = repo.session()!!
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
        )
        // A corrupt value in the overlay highlight slot makes the preference
        // read throw instead of reporting a confirmed off toggle.
        sp().edit().putString("jiten_highlight_overlay", "not-a-boolean").commit()

        assertFalse(highlighter.isEligible(SourceLangId.JA))
        assertEquals(JitenUpdateCheck.UNKNOWN, highlighter.updateCheck(SourceLangId.JA, session))
        assertFalse(highlighter.isCurrent(SourceLangId.JA, session))
    }

    // ── source-text span highlighter ───────────────────────────────────

    @Test fun `span highlighter maps Jiten states to palette colors and omits neutral states`() = runBlocking {
        configureKey()
        val entries = mapOf(
            "食べる" to entry(3, "食べる", "たべる"),
            "飲む" to entry(4, "飲む", "のむ"),
            "見る" to entry(5, "見る", "みる"),
            "消す" to entry(6, "消す", "けす"),
            "来る" to entry(7, "来る", "くる"),
            "泳ぐ" to entry(8, "泳ぐ", "およぐ"),
        )
        val lookups = mutableListOf<Pair<String, String?>>()
        val highlighter = highlighter { word, reading ->
            lookups += word to reading
            entries[word]?.let { DictionaryResponse(listOf(it)) }
        }
        val spans = listOf(
            tapSpan(0..1, "食べる", "たべる"),
            tapSpan(2..3, "飲む", ""),
            tapSpan(4..5, "見る", "みる"),
            tapSpan(6..7, "消す", "けす"),
            tapSpan(8..9, "来る", "くる"),
            tapSpan(10..11, "泳ぐ", "およぐ"),
            // Same identity at another range gets the same color; a duplicate
            // range is claimed once (even with different token metadata).
            tapSpan(12..13, "食べる", "たべる"),
            tapSpan(2..3, "飲む", "のむ"),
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
                resolvedRow(8, "泳ぐ", "およぐ", 0),
            ),
        )
        transport.respond(
            200,
            lookupBatchBody(
                listOf(0), listOf(1), listOf(5), listOf(3), listOf(4), listOf(1, 4),
            ),
        )

        val result = highlighter.highlightsForSpans(
            SourceLangId.JA,
            spans,
        )

        assertEquals("unique dictionary lookups only", 6, lookups.size)
        assertEquals("食べる" to "たべる", lookups[0])
        assertEquals("blank token reading is passed as no hint", "飲む" to null, lookups[1])
        assertEquals("two calls for all identities", callsBefore + 2, transport.calls.size)
        val resolveCall = transport.calls[callsBefore]
        assertEquals(
            """{"pairs":[{"word":"食べる","reading":"たべる"},{"word":"飲む","reading":"のむ"},""" +
                """{"word":"見る","reading":"みる"},{"word":"消す","reading":"けす"},""" +
                """{"word":"来る","reading":"くる"},{"word":"泳ぐ","reading":"およぐ"}]}""",
            resolveCall.body,
        )
        val lookupCall = transport.calls[callsBefore + 1]
        assertEquals(
            """{"words":[[3,0],[4,1],[5,2],[6,3],[7,0],[8,0]]}""",
            lookupCall.body,
        )
        assertEquals(
            mapOf(
                0..1 to JITEN_COLOR_NEW,
                2..3 to JITEN_COLOR_LEARNING,
                6..7 to JITEN_COLOR_MUTED,
                8..9 to JITEN_COLOR_DUE,
                10..11 to JITEN_COLOR_DUE,
                12..13 to JITEN_COLOR_NEW,
            ),
            result.colors,
        )
        assertNull("mastered has no color", result.colors[4..5])
        assertTrue(result.isCurrent())
    }

    @Test fun `span highlights respect non JA, unconfigured key, toggle off and empty spans`() = runBlocking {
        var lookups = 0
        installEngine(SourceLangId.JA) { _, _ ->
            lookups++
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        installEngine(SourceLangId.EN) { _, _ ->
            lookups++
            DictionaryResponse(listOf(entry(4, "eat", "eat")))
        }
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = prefs,
            repository = repo,
        )
        val spans = listOf(tapSpan(0..1, "食べる", "たべる"))

        configureKey()
        assertTrue(
            highlighter.highlightsForSpans(
                SourceLangId.EN, spans,
            ).colors.isEmpty(),
        )
        assertEquals("non-JA never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())

        prefs.jitenHighlightOverlay = false
        assertTrue(
            highlighter.highlightsForSpans(
                SourceLangId.JA, spans,
            ).colors.isEmpty(),
        )
        assertEquals("toggle off never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())

        prefs.jitenHighlightOverlay = true
        prefs.jitenShowStatus = false
        assertTrue(
            "status display flag does not gate span highlights",
            highlighter.isEligible(SourceLangId.JA),
        )
        prefs.jitenShowStatus = true
        sp().edit().remove("jiten_api_key").commit()
        assertTrue(
            highlighter.highlightsForSpans(
                SourceLangId.JA, spans,
            ).colors.isEmpty(),
        )
        assertEquals("no key never consults the local dictionary", 0, lookups)
        assertTrue(transport.calls.isEmpty())

        configureKey()
        assertTrue(
            highlighter.highlightsForSpans(
                SourceLangId.JA, emptyList(),
            ).colors.isEmpty(),
        )
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun `span with no dictionary identity has no highlights and makes no network calls`() = runBlocking {
        configureKey()
        val highlighter = highlighter { _, _ -> null }
        val result = highlighter.highlightsForSpans(
            SourceLangId.JA,
            listOf(tapSpan(0..1, "無し", "なし")),
        )
        assertTrue(result.colors.isEmpty())
        assertTrue(result.rangesByIdentity.isEmpty())
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun `span resolver or state failure returns a current empty result with ranges`() = runBlocking {
        configureKey()
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val spans = listOf(tapSpan(0..1, "食べる", "たべる"))
        val identity = JitenWordIdentity(3, "食べる", "たべる", "食べる")

        transport.respond(500, """{"error":"down"}""")
        val failedResolve = highlighter.highlightsForSpans(
            SourceLangId.JA, spans,
        )
        assertTrue(failedResolve.colors.isEmpty())
        assertEquals(mapOf(identity to listOf(0..1)), failedResolve.rangesByIdentity)
        assertTrue("a current eligible failure still merges newer overrides", failedResolve.isCurrent())

        // Resolve works, state read fails after a warm cache: the
        // non-authoritative cached snapshot is not painted, but the result
        // remains current with the classification ranges.
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respond(200, lookupBatchBody(listOf(0)))
        val warm = highlighter.highlightsForSpans(
            SourceLangId.JA, spans,
        )
        assertEquals(mapOf(0..1 to JITEN_COLOR_NEW), warm.colors)
        assertTrue(warm.isCurrent())

        val callsBefore = transport.calls.size
        transport.respond(500, """{"error":"down"}""")
        val failed = highlighter.highlightsForSpans(
            SourceLangId.JA, spans,
        )
        assertTrue(failed.colors.isEmpty())
        assertEquals(mapOf(identity to listOf(0..1)), failed.rangesByIdentity)
        assertTrue("a current non-authoritative result still merges overrides", failed.isCurrent())
        assertEquals(1, transport.calls.size - callsBefore)
    }

    @Test fun `span resolve with an empty result is current with no colors`() = runBlocking {
        configureKey()
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val spans = listOf(tapSpan(0..1, "食べる", "たべる"))
        transport.respond(200, """{"resolved":[]}""")

        val result = highlighter.highlightsForSpans(SourceLangId.JA, spans)

        assertTrue(result.colors.isEmpty())
        assertEquals(
            mapOf(JitenWordIdentity(3, "食べる", "たべる", "食べる") to listOf(0..1)),
            result.rangesByIdentity,
        )
        assertTrue(result.isCurrent())
    }

    @Test fun `span highlight result stops being current on toggle off or account rotation`() = runBlocking {
        configureKey("ak_A")
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val spans = listOf(tapSpan(0..1, "食べる", "たべる"))
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respond(200, lookupBatchBody(listOf(0)))
        val result = highlighter.highlightsForSpans(SourceLangId.JA, spans)
        assertEquals(mapOf(0..1 to JITEN_COLOR_NEW), result.colors)
        assertTrue(result.isCurrent())

        prefs.jitenHighlightOverlay = false
        assertFalse("toggle off invalidates publication", result.isCurrent())
        prefs.jitenHighlightOverlay = true
        assertTrue(result.isCurrent())

        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_B").getOrThrow()
        assertFalse("account rotation invalidates publication", result.isCurrent())
    }

    @Test fun `account rotation while a span status lookup is in flight returns no colors`() = runBlocking {
        configureKey("ak_A")
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val spans = listOf(tapSpan(0..1, "食べる", "たべる"))
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respondDelayed(200, lookupBatchBody(listOf(0)), gate) { entered.complete(Unit) }

        val pending = async(Dispatchers.Default) {
            highlighter.highlightsForSpans(SourceLangId.JA, spans)
        }
        withTimeout(3000) { entered.await() }
        transport.respond(200, """{"mastered":0}""")
        repo.connect("ak_B").getOrThrow()
        gate.complete(Unit)

        val result = withTimeout(3000) { pending.await() }
        assertTrue("the old account's colors are not returned", result.colors.isEmpty())
        assertFalse(result.isCurrent())
    }

    @Test fun `malformed preferences degrade to no highlights`() = runBlocking {
        val failingPrefs = Prefs(ctx, TestSecretCodec(encryptWorks = true, decryptWorks = false))
        // Seed a readable key under a working codec, then read it under a
        // codec that has lost the key: the guard read throws or yields no
        // key; either way highlights are empty, not a crash.
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining", true))
        var lookups = 0
        installEngine(SourceLangId.JA) { _, _ ->
            lookups++
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = failingPrefs,
            repository = repo,
        )
        val result = highlighter.highlights(
            SourceLangId.JA,
            listOf(line()),
            listOf(listOf(TokenSpan("食べる", "食べる", "たべる"))),
        )
        assertTrue(result.colors.isEmpty())
        assertEquals(0, lookups)
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun `malformed preferences degrade span highlights to none`() = runBlocking {
        val failingPrefs = Prefs(ctx, TestSecretCodec(encryptWorks = true, decryptWorks = false))
        assertTrue(prefs.replaceJitenAccount("ak_A", 9, "Mining", true))
        var lookups = 0
        installEngine(SourceLangId.JA) { _, _ ->
            lookups++
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val highlighter = JitenOverlayHighlighter(
            context = ctx,
            prefs = failingPrefs,
            repository = repo,
        )
        val result = highlighter.highlightsForSpans(
            SourceLangId.JA,
            listOf(tapSpan(0..1, "食べる", "たべる")),
        )
        assertTrue(result.colors.isEmpty())
        assertEquals(0, lookups)
        assertTrue(transport.calls.isEmpty())
    }

    @Test fun `same tokens get the same Jiten state colors in boxes and source text`() = runBlocking {
        configureKey()
        val words = listOf(
            Triple("新語", "しんご", 3L),
            Triple("学習", "がくしゅう", 4L),
            Triple("期限", "きげん", 5L),
            Triple("禁止", "きんし", 6L),
            Triple("習得", "しゅうとく", 7L),
        )
        val entries = words.associate { (w, r, id) -> w to entry(id, w, r) }
        val highlighter = highlighter { word, _ ->
            entries[word]?.let { DictionaryResponse(listOf(it)) }
        }
        val tokens = words.map { (w, r, _) -> TokenSpan(w, w, r) }
        val resolved = resolvedBody(
            *words.map { (w, r, id) -> resolvedRow(id.toInt(), w, r, 0) }.toTypedArray(),
        )
        val states = lookupBatchBody(
            listOf(0), // New
            listOf(1), // Learning
            listOf(4), // Due
            listOf(3), // Blacklisted
            listOf(5), // Mastered (neutral -> no highlight)
        )

        transport.respond(200, resolved)
        transport.respond(200, states)
        val boxes = highlighter.highlights(SourceLangId.JA, listOf(line()), listOf(tokens))
        assertEquals(
            mapOf(
                (0 to 0) to JITEN_COLOR_NEW,
                (0 to 1) to JITEN_COLOR_LEARNING,
                (0 to 2) to JITEN_COLOR_DUE,
                (0 to 3) to JITEN_COLOR_MUTED,
            ),
            boxes.colors,
        )
        assertNull("neutral/mastered box has no highlight", boxes.colors[0 to 4])

        // Same identities, so only the state read runs from the warm cache.
        transport.respond(200, states)
        val spans = words.mapIndexed { i, (w, r, _) ->
            tapSpan((i * 2)..(i * 2 + 1), w, r)
        }
        val text = highlighter.highlightsForSpans(
            SourceLangId.JA,
            spans,
        )

        for (i in 0 until 4) {
            val boxColor = boxes.colors[0 to i]!!
            assertEquals("state $i matches between boxes and text", boxColor, text.colors[(i * 2)..(i * 2 + 1)])
        }
        assertNull(
            "neutral/mastered text has no highlight",
            text.colors[8..9],
        )
        assertTrue(text.isCurrent())
    }

    @Test fun `span highlighter returns ranges for an authoritative neutral result with no colors`() = runBlocking {
        configureKey()
        val highlighter = highlighter { _, _ ->
            DictionaryResponse(listOf(entry(3, "食べる", "たべる")))
        }
        val spans = listOf(tapSpan(0..1, "食べる", "たべる"))
        transport.respond(200, resolvedBody(resolvedRow(3, "食べる", "たべる", 0)))
        transport.respond(200, lookupBatchBody(listOf(5)))

        val result = highlighter.highlightsForSpans(SourceLangId.JA, spans)

        assertTrue("mastered gets no color", result.colors.isEmpty())
        assertEquals(
            mapOf(JitenWordIdentity(3, "食べる", "たべる", "食べる") to listOf(0..1)),
            result.rangesByIdentity,
        )
        assertTrue(result.isCurrent())
    }

    @Test fun `span identity uses the resolved span reading matching the lens row`() = runBlocking {
        configureKey()
        val entry = DictionaryEntry(
            slug = "食べる",
            packId = 3,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(
                Headword("食べる", "たべる"),
                Headword("食べる", "たべた"),
            ),
            senses = emptyList(),
        )
        val lookups = mutableListOf<Pair<String, String?>>()
        val highlighter = highlighter { word, reading ->
            lookups += word to reading
            if (word == "食べる") DictionaryResponse(listOf(entry)) else null
        }
        val token = TokenSpan("食べた", "食べる", "たべた")
        // The resolved span reading (たべる) differs from the token's hint
        // (たべた): lookup and identity must follow the resolved span reading,
        // which is the row the source lens shows and acts on.
        val span = SourceWordLookup.TapSpan(0..2, "食べる", "たべる", token)
        transport.respond(
            200,
            resolvedBody(resolvedRow(3, "食べる", "たべる", 0)),
        )
        transport.respond(200, lookupBatchBody(listOf(4)))

        val result = highlighter.highlightsForSpans(
            SourceLangId.JA,
            listOf(span),
        )

        assertEquals(listOf("食べる" to "たべる"), lookups)
        assertEquals(
            """{"pairs":[{"word":"食べる","reading":"たべる"}]}""",
            transport.calls[0].body,
        )
        assertEquals("""{"words":[[3,0]]}""", transport.calls[1].body)
        assertEquals(mapOf(0..2 to JITEN_COLOR_DUE), result.colors)
        assertEquals(
            mapOf(JitenWordIdentity(3, "食べる", "たべる", "食べた") to listOf(0..2)),
            result.rangesByIdentity,
        )
    }

    @Test fun `same-surface spans keep distinct identities and ranges`() = runBlocking {
        configureKey()
        val entry = DictionaryEntry(
            slug = "明日",
            packId = 3,
            isCommon = false,
            tags = emptyList(),
            jlpt = emptyList(),
            headwords = listOf(
                Headword("明日", "あした"),
                Headword("明日", "あす"),
            ),
            senses = emptyList(),
        )
        val highlighter = highlighter { word, _ ->
            if (word == "明日") DictionaryResponse(listOf(entry)) else null
        }
        val spans = listOf(
            tapSpan(0..1, "明日", "あした", surface = "明日"),
            tapSpan(3..4, "明日", "あす", surface = "明日"),
        )
        transport.respond(
            200,
            resolvedBody(
                resolvedRow(3, "明日", "あした", 0),
                resolvedRow(3, "明日", "あす", 1),
            ),
        )
        transport.respond(200, lookupBatchBody(listOf(0), listOf(1)))

        val result = highlighter.highlightsForSpans(
            SourceLangId.JA,
            spans,
        )

        assertEquals(mapOf(0..1 to JITEN_COLOR_NEW, 3..4 to JITEN_COLOR_LEARNING), result.colors)
        assertEquals(
            mapOf(
                JitenWordIdentity(3, "明日", "あした", "明日") to listOf(0..1),
                JitenWordIdentity(3, "明日", "あす", "明日") to listOf(3..4),
            ),
            result.rangesByIdentity,
        )
    }
}
