package com.playtranslate.jiten

import com.playtranslate.PtJson
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * JSON client for the Jiten API (`https://api.jiten.moe/api`). Every call
 * carries `X-Api-Key` when the key is non-blank; a non-2xx answer becomes
 * [JitenApiException] with the status code only, never the body (the body
 * can echo the key or account data). A 2xx body that does not decode also
 * becomes a sanitized [JitenApiException] that keeps the status but drops the
 * original decoding exception and message, which can quote the raw JSON.
 * Logs nothing.
 *
 * Authoritative per-word known state is read from the authenticated
 * `POST reader/lookup-vocabulary` route; the public `GET .../known-state`
 * route answers `[0]` anonymously and cannot prove the key is valid.
 */
class JitenClient(
    private val transport: JitenTransport,
    private val baseUrl: String = "https://api.jiten.moe/api",
    private val json: Json = PtJson.lenient,
) {

    suspend fun validate(apiKey: String): JitenKnownAmount =
        query(apiKey, "GET", "user/vocabulary/known-ids/amount")

    suspend fun fetchTrackedKeys(apiKey: String): List<JitenKey> =
        query(apiKey, "GET", "user/vocabulary/known-ids")

    suspend fun lookupKnownStates(apiKey: String, key: JitenKey): List<Int> {
        val payload = json.encodeToString(
            JitenLookupVocabularyRequest(listOf(listOf(key.wordId, key.readingIndex))),
        )
        val response = request(apiKey, "POST", "reader/lookup-vocabulary", payload)
        val decoded: JitenLookupVocabularyResponse = decode(response)
        // Exactly one row answers the one requested word. A missing/extra row
        // is an incomplete or misaligned response, never an authoritative
        // empty state; the inner row may still be a valid empty list.
        if (decoded.result.size != 1) {
            throw JitenApiException(
                response.code,
                "Jiten lookup response was incomplete (HTTP ${response.code})",
            )
        }
        return decoded.result.first()
    }

    suspend fun fetchFrequency(apiKey: String, key: JitenKey): JitenFrequency =
        query(apiKey, "GET", "vocabulary/${key.wordId}/${key.readingIndex}/frequency-ranks")

    suspend fun fetchStudyDecks(apiKey: String): List<JitenStudyDeck> =
        query(apiKey, "GET", "srs/study-decks")

    /** Resolves [word] (with optional [reading] hint) and returns the full
     *  echoed item, whose word/reading the caller validates before reducing
     *  it to a [JitenKey]; null when Jiten resolved nothing with a positive
     *  id. */
    suspend fun resolveWord(apiKey: String, word: String, reading: String?): JitenResolvedWord? {
        val payload = json.encodeToString(
            JitenResolveWordsRequest(pairs = listOf(JitenResolvePair(word, reading ?: ""))),
        )
        val decoded: JitenResolveWordsResponse =
            query(apiKey, "POST", "user/vocabulary/resolve-words", payload)
        return decoded.resolved.firstOrNull { it.wordId > 0 }
    }

    suspend fun addDeckWord(
        apiKey: String,
        deckId: Int,
        key: JitenKey,
        sentence: String?,
        source: String?,
    ): JitenAddDeckWordResponse {
        val payload = json.encodeToString(
            JitenAddDeckWordRequest(
                wordId = key.wordId,
                readingIndex = key.readingIndex,
                sentence = sentence,
                source = source,
            ),
        )
        return query(apiKey, "POST", "srs/study-decks/$deckId/words", payload)
    }

    suspend fun setVocabularyState(apiKey: String, key: JitenKey, state: String) {
        val payload = json.encodeToString(
            JitenSetVocabularyStateRequest(key.wordId, key.readingIndex, state),
        )
        request(apiKey, "POST", "srs/set-vocabulary-state", payload)
    }

    private suspend fun request(
        apiKey: String,
        method: String,
        path: String,
        body: String? = null,
    ): JitenHttpResponse {
        val headers = if (apiKey.isNotBlank()) mapOf("X-Api-Key" to apiKey) else emptyMap()
        val response = transport.request(method, "$baseUrl/$path", headers, body)
        if (response.code !in 200..299) {
            throw JitenApiException(response.code, "Jiten request failed (HTTP ${response.code})")
        }
        return response
    }

    /** Sends the request and decodes the 2xx body as [T]; every decode failure
     *  becomes a [JitenApiException] carrying only the HTTP status, since the
     *  serializer's message can quote the raw response. */
    private suspend inline fun <reified T> query(
        apiKey: String,
        method: String,
        path: String,
        body: String? = null,
    ): T = decode(request(apiKey, method, path, body))

    private inline fun <reified T> decode(response: JitenHttpResponse): T =
        try {
            json.decodeFromString<T>(response.body)
        } catch (e: Exception) {
            throw JitenApiException(
                response.code,
                "Jiten response could not be decoded (HTTP ${response.code})",
            )
        }
}
