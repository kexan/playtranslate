package com.playtranslate.jiten

import com.playtranslate.net.PtHttp
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class JitenClientTest {
    private val transport = RecordingTransport()
    private val client = JitenClient(transport)

    @Test fun `tracked keys hit authenticated endpoint`() = runBlocking {
        transport.respond(200, """[{"wordId":123,"readingIndex":2}]""")
        assertEquals(listOf(JitenKey(123, 2)), client.fetchTrackedKeys("ak_test"))
        assertEquals("GET", transport.last.method)
        assertEquals("https://api.jiten.moe/api/user/vocabulary/known-ids", transport.last.url)
        assertEquals("ak_test", transport.last.headers["X-Api-Key"])
    }

    @Test fun `401 and redirects become JitenApiException without body echo`() = runBlocking {
        transport.respond(401, """{"secret":"do-not-copy"}""")
        val e = runCatching { client.fetchTrackedKeys("ak_test") }.exceptionOrNull() as JitenApiException
        assertEquals(401, e.statusCode)
        assertFalse(e.message!!.contains("do-not-copy"))
        transport.respond(302, "moved")
        val r = runCatching { client.fetchTrackedKeys("ak_test") }.exceptionOrNull() as JitenApiException
        assertEquals(302, r.statusCode)
    }

    @Test fun `resolve posts a pair and returns full echoed item`() = runBlocking {
        transport.respond(200, """{"resolved":[{"word":"食べる","reading":"たべる","wordId":1358280,"readingIndex":1}]}""")
        val resolved = client.resolveWord("ak_test", "食べる", "たべる")
        assertEquals("食べる", resolved?.word)
        assertEquals("たべる", resolved?.reading)
        assertEquals(1358280, resolved?.wordId)
        assertEquals(1, resolved?.readingIndex)
        assertTrue(transport.last.body!!.contains("\"pairs\""))
        assertFalse(transport.last.body!!.contains("\"parseWords\":true"))
    }

    @Test fun `add word omits null sentence and posts marked sentence and source`() = runBlocking {
        transport.respond(200, """{"success":true,"sentenceStored":true,"sentenceLimitReached":false}""")
        val r = client.addDeckWord("ak_test", 9, JitenKey(1, 0), "**食べる**。", "PlayTranslate")
        assertTrue(r.success)
        assertEquals(true, r.sentenceStored)
        assertEquals("https://api.jiten.moe/api/srs/study-decks/9/words", transport.last.url)
        assertTrue(transport.last.body!!.contains("\"sentence\":\"**食べる**。\""))

        transport.respond(200, """{"success":true,"sentenceStored":null,"sentenceLimitReached":false}""")
        client.addDeckWord("ak_test", 9, JitenKey(1, 0), null, "PlayTranslate")
        assertFalse(transport.last.body!!.contains("\"sentence\""))
    }

    @Test fun `set state, frequency, known states and decks decode`() = runBlocking {
        transport.respond(200, """{"success":true}""")
        client.setVocabularyState("ak_test", JitenKey(5, 1), "neverForget-add")
        assertEquals("https://api.jiten.moe/api/srs/set-vocabulary-state", transport.last.url)
        assertTrue(transport.last.body!!.contains("\"state\":\"neverForget-add\""))

        transport.respond(200, """{"global":{"rank":42,"percentage":0.12,"amount":7}}""")
        assertEquals(42, client.fetchFrequency("ak_test", JitenKey(123, 0)).global.rank)

        transport.respond(200, """{"result":[[1,5]],"decks":[[7]],"leeches":[false]}""")
        assertEquals(
            JitenLookupRow(listOf(1, 5), listOf(7)),
            client.lookupKnownStates("ak_test", JitenKey(123, 2)),
        )
        assertEquals("POST", transport.last.method)
        assertEquals("https://api.jiten.moe/api/reader/lookup-vocabulary", transport.last.url)
        assertEquals("ak_test", transport.last.headers["X-Api-Key"])
        assertTrue(transport.last.body!!.contains("\"words\":[[123,2]]"))

        transport.respond(
            200,
            """[{"userStudyDeckId":5,"name":"Mining","deckType":2,"isActive":true},""" +
                """{"userStudyDeckId":6,"name":"Paused","deckType":2,"isActive":false}]""",
        )
        val studyDecks = client.fetchStudyDecks("ak_test")
        assertEquals(5, studyDecks[0].userStudyDeckId)
        assertTrue(studyDecks[0].isActive)
        assertEquals(6, studyDecks[1].userStudyDeckId)
        assertFalse(studyDecks[1].isActive)
    }

    @Test fun `deck word keys decode and reject invalid keys sanitized`() = runBlocking {
        transport.respond(200, """[{"wordId":10,"readingIndex":2},{"wordId":11,"readingIndex":0}]""")
        assertEquals(
            listOf(JitenKey(10, 2), JitenKey(11, 0)),
            client.fetchDeckWordKeys("ak_test", 9),
        )
        assertEquals("GET", transport.last.method)
        assertEquals(
            "https://api.jiten.moe/api/srs/study-decks/9/word-keys",
            transport.last.url,
        )
        assertEquals("ak_test", transport.last.headers["X-Api-Key"])

        for (body in listOf(
            """[{"wordId":0,"readingIndex":0}]""",
            """[{"wordId":10,"readingIndex":256}]""",
            """[{"wordId":"bad","readingIndex":0}]""",
            """{"keys":[]}""",
        )) {
            transport.respond(200, body)
            val e = runCatching {
                client.fetchDeckWordKeys("ak_test", 9)
            }.exceptionOrNull()
            assertTrue("expected JitenApiException for $body, got $e", e is JitenApiException)
            e as JitenApiException
            assertEquals(200, e.statusCode)
            assertFalse(e.message.orEmpty().contains(body))
            assertNull(e.cause)
        }
    }

    @Test fun `review posts rating and client request id with sanitized errors`() = runBlocking {
        transport.respond(200, """{"success":true}""")
        client.reviewWord("ak_test", JitenKey(1358280, 1), JitenReviewRating.AGAIN, "cid-1")
        assertEquals("POST", transport.last.method)
        assertEquals("https://api.jiten.moe/api/srs/review", transport.last.url)
        assertEquals("ak_test", transport.last.headers["X-Api-Key"])
        val body = transport.last.body!!
        assertTrue(body.contains("\"wordId\":1358280"))
        assertTrue(body.contains("\"readingIndex\":1"))
        assertTrue(body.contains("\"rating\":1"))
        assertTrue(body.contains("\"clientRequestId\":\"cid-1\""))
        assertEquals(1, JitenReviewRating.AGAIN.rating)
        assertEquals(2, JitenReviewRating.HARD.rating)
        assertEquals(3, JitenReviewRating.GOOD.rating)
        assertEquals(4, JitenReviewRating.EASY.rating)

        for ((rating, expected) in listOf(
            JitenReviewRating.AGAIN to 1,
            JitenReviewRating.HARD to 2,
            JitenReviewRating.GOOD to 3,
            JitenReviewRating.EASY to 4,
        )) {
            transport.respond(200, """{"success":true}""")
            client.reviewWord("ak_test", JitenKey(1358280, 1), rating, "cid-$expected")
            val posted = transport.last.body!!
            assertTrue(posted, posted.contains("\"rating\":$expected"))
            assertTrue(posted, posted.contains("\"clientRequestId\":\"cid-$expected\""))
        }
        transport.respond(200, """{"success":true}""")
        client.reviewWord("ak_test", JitenKey(1358280, 1), JitenReviewRating.GOOD, "cid-2")
        assertTrue(transport.last.body!!.contains("\"rating\":3"))
        assertTrue(transport.last.body!!.contains("\"clientRequestId\":\"cid-2\""))

        transport.respond(401, """{"secret":"do-not-copy"}""")
        val e = runCatching {
            client.reviewWord("ak_test", JitenKey(1, 0), JitenReviewRating.GOOD, "cid-3")
        }.exceptionOrNull() as JitenApiException
        assertEquals(401, e.statusCode)
        assertFalse(e.message!!.contains("do-not-copy"))
        assertNull(e.cause)
    }

    @Test fun `resolveWords batches pairs and preserves every echoed row`() = runBlocking {
        transport.respond(
            200,
            """{"resolved":[{"word":"食べる","reading":"たべる","wordId":123,"readingIndex":1},{"word":"飲む","reading":"のむ","wordId":0,"readingIndex":0}]}""",
        )
        val rows = client.resolveWords(
            "ak_test",
            listOf(JitenResolvePair("食べる", "たべる"), JitenResolvePair("飲む", "のむ")),
        )
        assertEquals(2, rows.size)
        assertEquals(123, rows[0].wordId)
        assertEquals(1, rows[0].readingIndex)
        assertEquals(0, rows[1].wordId)
        assertEquals("POST", transport.last.method)
        assertEquals("https://api.jiten.moe/api/user/vocabulary/resolve-words", transport.last.url)
        assertEquals("ak_test", transport.last.headers["X-Api-Key"])
        assertTrue(
            transport.last.body!!.contains(
                "\"pairs\":[{\"word\":\"食べる\",\"reading\":\"たべる\"},{\"word\":\"飲む\",\"reading\":\"のむ\"}]",
            ),
        )
        assertFalse(transport.last.body!!.contains("\"parseWords\":true"))

        val calls = transport.calls.size
        assertTrue(client.resolveWords("ak_test", emptyList()).isEmpty())
        assertEquals(calls, transport.calls.size)
    }

    @Test fun `lookupKnownStatesBatch sends all keys and requires one aligned row each`() = runBlocking {
        transport.respond(200, """{"result":[[1,5],[],[]],"decks":[[7],[],[]]}""")
        val rows = client.lookupKnownStatesBatch(
            "ak_test",
            listOf(JitenKey(10, 0), JitenKey(20, 1), JitenKey(30, 2)),
        )
        assertEquals(
            listOf(
                JitenLookupRow(listOf(1, 5), listOf(7)),
                JitenLookupRow(emptyList(), emptyList()),
                JitenLookupRow(emptyList(), emptyList()),
            ),
            rows,
        )
        assertEquals("POST", transport.last.method)
        assertEquals("https://api.jiten.moe/api/reader/lookup-vocabulary", transport.last.url)
        assertEquals("ak_test", transport.last.headers["X-Api-Key"])
        assertTrue(transport.last.body!!.contains("\"words\":[[10,0],[20,1],[30,2]]"))

        val calls = transport.calls.size
        assertEquals(emptyList<JitenLookupRow>(), client.lookupKnownStatesBatch("ak_test", emptyList()))
        assertEquals(calls, transport.calls.size)

        for (body in listOf(
            "{}",
            """{"result":[[1]]}""",
            """{"result":[[1],[2],[3],[4]]}""",
            """{"result":[[1],[2],[3]]}""",
            """{"result":[[1],[2],[3]],"decks":[[7]]}""",
            """{"result":[[1],[2],[3]],"decks":[[7],[],[],[]]}""",
        )) {
            transport.respond(200, body)
            val e = runCatching {
                client.lookupKnownStatesBatch(
                    "ak_test",
                    listOf(JitenKey(1, 0), JitenKey(2, 0), JitenKey(3, 0)),
                )
            }.exceptionOrNull()
            assertTrue("expected JitenApiException for $body, got $e", e is JitenApiException)
            e as JitenApiException
            assertEquals(200, e.statusCode)
            assertFalse(e.message.orEmpty().contains(body))
            assertNull(e.cause)
        }

        transport.respond(401, """{"secret":"do-not-copy"}""")
        val unauthorized = runCatching {
            client.lookupKnownStatesBatch("ak_test", listOf(JitenKey(1, 0)))
        }.exceptionOrNull() as JitenApiException
        assertEquals(401, unauthorized.statusCode)
        assertFalse(unauthorized.message!!.contains("do-not-copy"))
        assertNull(unauthorized.cause)
    }

    @Test fun `lookup requires exactly one result row while accepting an empty inner row`() = runBlocking {
        transport.respond(200, """{"result":[[]],"decks":[[]]}""")
        assertEquals(
            JitenLookupRow(emptyList(), emptyList()),
            client.lookupKnownStates("ak_test", JitenKey(123, 2)),
        )

        for (body in listOf(
            "{}",
            """{"result":[]}""",
            """{"result":[[1],[2]]}""",
            """{"result":[[]]}""",
            """{"result":[[]],"decks":[]}""",
            """{"result":[[]],"decks":[[],[]]}""",
        )) {
            transport.respond(200, body)
            val e = runCatching {
                client.lookupKnownStates("ak_test", JitenKey(123, 2))
            }.exceptionOrNull()
            assertTrue("expected JitenApiException for $body, got $e", e is JitenApiException)
            e as JitenApiException
            assertEquals(200, e.statusCode)
            assertFalse(e.message.orEmpty().contains(body))
            assertNull(e.cause)
        }
    }

    @Test fun `validate decodes amount`() = runBlocking {
        transport.respond(200, """{"mastered":4,"young":2}""")
        assertEquals(4, client.validate("ak_new").mastered)
        assertEquals("ak_new", transport.last.headers["X-Api-Key"])
    }

    @Test fun `malformed response decoding throws sanitized JitenApiException`() = runBlocking {
        transport.respond(200, """{"secret":"sentinel-secret-value","wordId":"not-a-number"}""")
        val e = runCatching { client.fetchTrackedKeys("ak_test") }.exceptionOrNull()
        assertTrue("expected JitenApiException, got $e", e is JitenApiException)
        e as JitenApiException
        assertEquals(200, e.statusCode)
        assertFalse(e.message!!.contains("sentinel-secret-value"))
        assertNull(e.cause)
    }

    @Test fun `malformed api key header fails sanitized before sending`() = runBlocking {
        var sent = false
        val http = PtHttp.clientBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                // Terminal: this branch must never be reached, so record the
                // unexpected send and answer synthetically instead of hitting
                // the network via proceed().
                sent = true
                Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("unexpected")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val badKey = "ak_secret\nX-Evil: injected-sentinel"
        val e = runCatching {
            OkHttpJitenTransport(http).request(
                "GET",
                "https://api.jiten.moe/api/user/vocabulary/known-ids",
                mapOf("X-Api-Key" to badKey),
                null,
            )
        }.exceptionOrNull()
        assertTrue("expected IOException, got $e", e is IOException)
        assertFalse(e!!.message!!.contains("sentinel"))
        assertNull(e.cause)
        assertFalse(sent)
    }

    @Test fun `transport body read failure fails promptly instead of hanging`() = runBlocking {
        val truncated = object : ResponseBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength(): Long = 10L
            override fun source(): BufferedSource = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("truncated")
                override fun timeout(): Timeout = Timeout.NONE
                override fun close() {}
            }.buffer()
        }
        val http = PtHttp.clientBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(truncated)
                .build()
        }.build()
        val transport = OkHttpJitenTransport(http)
        val e = runCatching {
            withTimeout(2_000L) {
                transport.request("GET", "https://api.jiten.moe/api/user/vocabulary/known-ids", emptyMap(), null)
            }
        }.exceptionOrNull()
        assertTrue("expected IOException(truncated), got $e", e is IOException && e.message == "truncated")
    }
}
